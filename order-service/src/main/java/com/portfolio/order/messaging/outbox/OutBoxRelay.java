package com.portfolio.order.messaging.outbox;

import com.portfolio.order.messaging.config.RabbitConfig;
import com.portfolio.order.repository.OutBoxEventRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.amqp.AmqpException;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageBuilder;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.amqp.rabbit.connection.CorrelationData;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

@Slf4j
@Component
@RequiredArgsConstructor
public class OutBoxRelay {

    private static final int BATCH_SIZE = 50;
    private static final long CONFIRM_TIMEOUT_SECONDS = 5;

    private final OutBoxEventRepository repository;
    private final RabbitTemplate rabbitTemplate;

    @Scheduled(fixedDelayString = "${outbox.relay.delay-ms:1000}",
            initialDelayString = "${outbox.relay.delay-ms:1000}")
    @Transactional
    public void publishPending() {
        List<OutBoxEvent> pending = repository.findPendingForUpdate(BATCH_SIZE);
        if (pending.isEmpty()) {
            return;
        }

        for (OutBoxEvent event : pending) {
            try {
                publish(event);
                event.markPublished();
                log.info("Evento {} publicado ({})", event.getId(), event.getRoutingKey());
            } catch (AmqpException | ExecutionException | TimeoutException e) {
                log.warn("Falha ao publicar o evento {}, tentando de novo no próximo ciclo", event.getId(), e);
                break;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
    }

    private void publish(OutBoxEvent event)
            throws ExecutionException, InterruptedException, TimeoutException {
        Message message = MessageBuilder
                .withBody(event.getPayload().getBytes(StandardCharsets.UTF_8))
                .setContentType(MessageProperties.CONTENT_TYPE_JSON)
                .setContentEncoding("UTF-8")
                .build();

        CorrelationData correlation = new CorrelationData(event.getId().toString());
        rabbitTemplate.send(RabbitConfig.ORDERS_EXCHANGE, event.getRoutingKey(), message, correlation);

        CorrelationData.Confirm confirm = correlation.getFuture().get(CONFIRM_TIMEOUT_SECONDS, TimeUnit.SECONDS);
        if (!confirm.isAck()) {
            throw new AmqpException("Broker rejeitou o evento " + event.getId() + ": " + confirm.getReason());
        }
        if (correlation.getReturned() != null) {
            throw new AmqpException("Evento " + event.getId() + " não tem rota (nenhuma fila ligada)");
        }
    }
}