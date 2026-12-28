package com.querypilot.query.job;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.amqp.core.Queue;
import org.springframework.amqp.core.QueueBuilder;
import org.springframework.amqp.rabbit.annotation.EnableRabbit;
import org.springframework.amqp.support.converter.Jackson2JsonMessageConverter;
import org.springframework.boot.rabbitmq.autoconfigure.RabbitAutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;

/**
 * RabbitMQ topology for the async query-job transport. Loaded — together with
 * Spring Boot's {@code RabbitAutoConfiguration}, which is excluded by default
 * (see {@code application.yml}) — only when
 * {@code querypilot.messaging.enabled=true}. In baseline mode none of this
 * exists, so there is no connection factory and no connection attempt.
 *
 * <p>Topology (minimal — no custom exchange):
 * <pre>
 *   publish → (default exchange) → routing key "query.process" → queue query.process
 *   reject  → dead-letter via (default exchange) → routing key "query.process.dlq" → queue query.process.dlq
 * </pre>
 */
@Configuration
@ConditionalOnProperty(prefix = "querypilot.messaging", name = "enabled", havingValue = "true")
@Import(RabbitAutoConfiguration.class)
@EnableRabbit
public class QueryJobMessagingConfig {

    public static final String QUEUE = "query.process";
    public static final String DEAD_LETTER_QUEUE = "query.process.dlq";

    @Bean
    public Queue queryProcessQueue() {
        return QueueBuilder.durable(QUEUE)
                .deadLetterExchange("")
                .deadLetterRoutingKey(DEAD_LETTER_QUEUE)
                .build();
    }

    @Bean
    public Queue queryProcessDeadLetterQueue() {
        return QueueBuilder.durable(DEAD_LETTER_QUEUE).build();
    }

    @Bean
    public Jackson2JsonMessageConverter queryJobMessageConverter(ObjectMapper objectMapper) {
        return new Jackson2JsonMessageConverter(objectMapper);
    }
}
