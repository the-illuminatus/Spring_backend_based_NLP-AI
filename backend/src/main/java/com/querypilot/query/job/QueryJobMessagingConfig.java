package com.querypilot.query.job;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.amqp.core.Queue;
import org.springframework.amqp.core.QueueBuilder;
import org.springframework.amqp.rabbit.annotation.EnableRabbit;
import org.springframework.amqp.support.converter.Jackson2JsonMessageConverter;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Value;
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
 *   held    → (default exchange) → queue query.process.recheck → TTL expires → queue query.process
 * </pre>
 */
@Configuration
@ConditionalOnProperty(prefix = "querypilot.messaging", name = "enabled", havingValue = "true")
@Import(RabbitAutoConfiguration.class)
@EnableRabbit
public class QueryJobMessagingConfig {

    public static final String QUEUE = "query.process";
    public static final String DEAD_LETTER_QUEUE = "query.process.dlq";
    public static final String RECHECK_QUEUE = "query.process.recheck";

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

    /** Delay queue without a consumer: expired messages return to {@link #QUEUE}. */
    @Bean
    public Queue queryProcessRecheckQueue() {
        return QueueBuilder.durable(RECHECK_QUEUE)
                .deadLetterExchange("")
                .deadLetterRoutingKey(QUEUE)
                .build();
    }

    @Bean
    public QueryJobRecheckPublisher queryJobRecheckPublisher(
            RabbitTemplate rabbitTemplate,
            @Value("${querypilot.messaging.recheck-delay-ms:15000}") long delayMs,
            @Value("${querypilot.messaging.max-rechecks:40}") int maxRechecks) {
        return new QueryJobRecheckPublisher(rabbitTemplate, delayMs, maxRechecks);
    }

    @Bean
    public Jackson2JsonMessageConverter queryJobMessageConverter(ObjectMapper objectMapper) {
        return new Jackson2JsonMessageConverter(objectMapper);
    }
}
