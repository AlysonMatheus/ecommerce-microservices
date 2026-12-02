package com.portfolio.inventory.containers;

import com.portfolio.inventory.messaging.config.RabbitConfig;
import com.portfolio.inventory.messaging.outbox.OutBoxRelay;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.amqp.AmqpException;
import org.springframework.amqp.core.AmqpAdmin;
import org.springframework.amqp.core.BindingBuilder;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.amqp.core.Queue;
import org.springframework.amqp.core.QueueBuilder;
import org.springframework.amqp.core.TopicExchange;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.SpyBean;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;

import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doCallRealMethod;

@SpringBootTest
@Import(ContainersConfig.class)
@TestPropertySource(properties = "outbox.relay.delay-ms=3600000")
@DisplayName("Testes de integração do relay do outbox")
class OutboxRelayIT {

    private static final String TEST_QUEUE = "test.outbox.relay.queue";
    private static final String TEST_KEY = "test.relay";

    @Autowired
    private OutBoxRelay outboxRelay;
    @Autowired
    private JdbcTemplate jdbcTemplate;
    @Autowired
    private AmqpAdmin amqpAdmin;
    @SpyBean
    private RabbitTemplate rabbitTemplate;

    @BeforeEach
    void setUp() {
        jdbcTemplate.execute("DELETE FROM outbox_events");

        TopicExchange exchange = new TopicExchange(RabbitConfig.ORDERS_EXCHANGE);
        Queue queue = QueueBuilder.nonDurable(TEST_QUEUE).build();
        amqpAdmin.declareExchange(exchange);
        amqpAdmin.declareQueue(queue);
        amqpAdmin.declareBinding(BindingBuilder.bind(queue).to(exchange).with(TEST_KEY));
        amqpAdmin.purgeQueue(TEST_QUEUE);
    }

    private void insertEvent(UUID id, String payload, LocalDateTime createdAt, boolean published) {
        jdbcTemplate.update(
                "INSERT INTO outbox_events (id, aggregate_id, routing_key, payload, created_at, published_at) "
                        + "VALUES (?, ?, ?, ?, ?, ?)",
                id, UUID.randomUUID(), TEST_KEY, payload,
                Timestamp.valueOf(createdAt), published ? Timestamp.valueOf(createdAt) : null);
    }

    private Timestamp publishedAt(UUID id) {
        return jdbcTemplate.queryForObject(
                "SELECT published_at FROM outbox_events WHERE id = ?", Timestamp.class, id);
    }

    private String body(Message message) {
        return new String(message.getBody(), StandardCharsets.UTF_8);
    }

    @Test
    @DisplayName("Deve publicar eventos pendentes do mais antigo para o mais novo como JSON bruto e preencher published_at")
    void shouldPublishPendingEventsInOrderAndMarkPublished() {
        LocalDateTime now = LocalDateTime.now();
        UUID oldest = UUID.randomUUID();
        UUID newest = UUID.randomUUID();
        UUID alreadyPublished = UUID.randomUUID();
        insertEvent(newest, "{\"step\":2}", now.minusMinutes(1), false);
        insertEvent(alreadyPublished, "{\"step\":0}", now.minusMinutes(3), true);
        insertEvent(oldest, "{\"step\":1}", now.minusMinutes(2), false);

        outboxRelay.publishPending();

        Message first = rabbitTemplate.receive(TEST_QUEUE, 2000);
        Message second = rabbitTemplate.receive(TEST_QUEUE, 2000);
        Message third = rabbitTemplate.receive(TEST_QUEUE, 300);

        assertThat(first).isNotNull();
        assertThat(body(first)).isEqualTo("{\"step\":1}");
        assertThat(first.getMessageProperties().getContentType()).isEqualTo(MessageProperties.CONTENT_TYPE_JSON);
        assertThat(first.getMessageProperties().getReceivedRoutingKey()).isEqualTo(TEST_KEY);

        assertThat(second).isNotNull();
        assertThat(body(second)).isEqualTo("{\"step\":2}");

        assertThat(third).as("o evento já publicado não pode sair de novo").isNull();

        assertThat(publishedAt(oldest)).isNotNull();
        assertThat(publishedAt(newest)).isNotNull();
    }

    @Test
    @DisplayName("Deve respeitar o limite de 50 eventos por ciclo do relay")
    void shouldRespectBatchLimitOf50Events() {
        LocalDateTime base = LocalDateTime.now().minusHours(1);
        List<UUID> ids = new ArrayList<>();
        for (int i = 0; i < 55; i++) {
            UUID id = UUID.randomUUID();
            ids.add(id);
            insertEvent(id, "{\"index\":" + i + "}", base.plusSeconds(i), false);
        }
        outboxRelay.publishPending();

        Integer published = jdbcTemplate.queryForObject(
                "SELECT count(*) FROM outbox_events WHERE published_at IS NOT NULL", Integer.class);
        List<UUID> pending = jdbcTemplate.queryForList(
                "SELECT id FROM outbox_events WHERE published_at IS NULL", UUID.class);
 
        assertThat(published).isEqualTo(50);
        assertThat(pending).containsExactlyInAnyOrderElementsOf(ids.subList(50, 55));
    }

    @Test
    @DisplayName("Deve interromper o lote se o broker falhar, mantendo os enviados marcados e os restantes pendentes")
    void shouldStopBatchOnFailureAndKeepRemainingPending() {
        LocalDateTime now = LocalDateTime.now();
        UUID ev1 = UUID.randomUUID();
        UUID ev2 = UUID.randomUUID();
        UUID ev3 = UUID.randomUUID();
        insertEvent(ev1, "{\"seq\":1}", now.minusMinutes(3), false);
        insertEvent(ev2, "{\"seq\":2}", now.minusMinutes(2), false);
        insertEvent(ev3, "{\"seq\":3}", now.minusMinutes(1), false);

        doCallRealMethod()
                .doThrow(new AmqpException("Falha simulada no broker"))
                .when(rabbitTemplate).send(eq(RabbitConfig.ORDERS_EXCHANGE), anyString(), any(Message.class));

        outboxRelay.publishPending();

        assertThat(publishedAt(ev1)).isNotNull();
        assertThat(publishedAt(ev2)).isNull();
        assertThat(publishedAt(ev3)).isNull();

        Message delivered = rabbitTemplate.receive(TEST_QUEUE, 2000);
        Message none = rabbitTemplate.receive(TEST_QUEUE, 300);
        assertThat(delivered).isNotNull();
        assertThat(body(delivered)).isEqualTo("{\"seq\":1}");
        assertThat(none).isNull();
    }

    @Test
    @DisplayName("Deve publicar os pendentes no ciclo seguinte quando o broker volta")
    void shouldPublishRemainingEventsAfterBrokerRecovers() {
        LocalDateTime now = LocalDateTime.now();
        UUID ev1 = UUID.randomUUID();
        UUID ev2 = UUID.randomUUID();
        UUID ev3 = UUID.randomUUID();
        insertEvent(ev1, "{\"seq\":1}", now.minusMinutes(3), false);
        insertEvent(ev2, "{\"seq\":2}", now.minusMinutes(2), false);
        insertEvent(ev3, "{\"seq\":3}", now.minusMinutes(1), false);

        doCallRealMethod()
                .doThrow(new AmqpException("Falha simulada no broker"))
                .when(rabbitTemplate).send(eq(RabbitConfig.ORDERS_EXCHANGE), anyString(), any(Message.class));
        outboxRelay.publishPending();

        Mockito.reset(rabbitTemplate);
        outboxRelay.publishPending();

        assertThat(publishedAt(ev2)).isNotNull();
        assertThat(publishedAt(ev3)).isNotNull();

        assertThat(body(rabbitTemplate.receive(TEST_QUEUE, 2000))).isEqualTo("{\"seq\":1}");
        assertThat(body(rabbitTemplate.receive(TEST_QUEUE, 2000))).isEqualTo("{\"seq\":2}");
        assertThat(body(rabbitTemplate.receive(TEST_QUEUE, 2000))).isEqualTo("{\"seq\":3}");
        assertThat(rabbitTemplate.receive(TEST_QUEUE, 300)).isNull();
    }
}