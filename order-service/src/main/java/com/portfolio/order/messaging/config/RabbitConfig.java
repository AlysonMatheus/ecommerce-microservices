package com.portfolio.order.messaging.config;

import org.springframework.amqp.core.*;
import org.springframework.amqp.support.converter.Jackson2JsonMessageConverter;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class RabbitConfig {

    public static final String ORDERS_EXCHANGE = "orders.exchange";
    public static final String ORDERS_DLX = "orders.dlx";

    public static final String ORDER_CREATED_KEY = "order.created";
    public static final String STOCK_RESERVED_KEY = "stock.reserved";
    public static final String STOCK_REJECTED_KEY = "stock.rejected";

    public static final String STOCK_RESERVED_QUEUE = "order.stock-reserved.queue";
    public static final String STOCK_RESERVED_DLQ = "order.stock-reserved.dlq";
    public static final String STOCK_RESERVED_DLQ_ROUTING_KEY = "order.stock-reserved.dlq";

    public static final String STOCK_REJECTED_QUEUE = "order.stock-rejected.queue";
    public static final String STOCK_REJECTED_DLQ = "order.stock-rejected.dlq";
    public static final String STOCK_REJECTED_DLQ_ROUTING_KEY = "order.stock-rejected.dlq";

    @Bean
    public TopicExchange ordersExchange() {
        return new TopicExchange(ORDERS_EXCHANGE);
    }

    @Bean
    public DirectExchange deadLetterExchange() {
        return ExchangeBuilder.directExchange(ORDERS_DLX)
                .durable(true)
                .build();
    }



    @Bean
    public Queue stockReservedQueue() {
        return QueueBuilder.durable(STOCK_RESERVED_QUEUE)
                .deadLetterExchange(ORDERS_DLX)
                .deadLetterRoutingKey(STOCK_RESERVED_DLQ_ROUTING_KEY)
                .build();
    }

    @Bean
    public Queue stockReservedDlq() {
        return QueueBuilder.durable(STOCK_RESERVED_DLQ).build();
    }

    @Bean
    public Binding stockReservedBinding(Queue stockReservedQueue, TopicExchange ordersExchange) {
        return BindingBuilder.bind(stockReservedQueue)
                .to(ordersExchange)
                .with(STOCK_RESERVED_KEY);
    }

    @Bean
    public Binding stockReservedDlqBinding(Queue stockReservedDlq, DirectExchange deadLetterExchange) {
        return BindingBuilder.bind(stockReservedDlq)
                .to(deadLetterExchange)
                .with(STOCK_RESERVED_DLQ_ROUTING_KEY);
    }

    @Bean
    public Queue stockRejectedQueue() {
        return QueueBuilder.durable(STOCK_REJECTED_QUEUE)
                .deadLetterExchange(ORDERS_DLX)
                .deadLetterRoutingKey(STOCK_REJECTED_DLQ_ROUTING_KEY)
                .build();
    }

    @Bean
    public Queue stockRejectedDlq() {
        return QueueBuilder.durable(STOCK_REJECTED_DLQ).build();
    }

    @Bean
    public Binding stockRejectedBinding(Queue stockRejectedQueue, TopicExchange ordersExchange) {
        return BindingBuilder.bind(stockRejectedQueue)
                .to(ordersExchange)
                .with(STOCK_REJECTED_KEY);
    }

    @Bean
    public Binding stockRejectedDlqBinding(Queue stockRejectedDlq, DirectExchange deadLetterExchange) {
        return BindingBuilder.bind(stockRejectedDlq)
                .to(deadLetterExchange)
                .with(STOCK_REJECTED_DLQ_ROUTING_KEY);
    }

    @Bean
    public Jackson2JsonMessageConverter messageConverter() {
        return new Jackson2JsonMessageConverter();
    }
}