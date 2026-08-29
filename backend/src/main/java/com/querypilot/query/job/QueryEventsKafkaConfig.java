package com.querypilot.query.job;

import org.apache.kafka.clients.admin.NewTopic;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.kafka.KafkaAutoConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.kafka.annotation.EnableKafka;
import org.springframework.kafka.config.TopicBuilder;

/**
 * Kafka setup for the query-lifecycle event stream. Loaded — together with
 * Spring Boot's {@code KafkaAutoConfiguration}, which is excluded by default
 * (see {@code application.yml}) — only when
 * {@code querypilot.messaging.enabled=true}. In baseline mode none of this
 * exists: no {@code KafkaTemplate}, no producer/consumer factory, no connection
 * attempt.
 *
 * <p>One topic, JSON messages, keyed by {@code jobId}. Single partition /
 * single replica — a local KRaft broker, and it keeps the whole lifecycle
 * globally ordered for the demo.
 */
@Configuration
@ConditionalOnProperty(prefix = "querypilot.messaging", name = "enabled", havingValue = "true")
@Import(KafkaAutoConfiguration.class)
@EnableKafka
public class QueryEventsKafkaConfig {

    public static final String TOPIC = "query.events";

    @Bean
    public NewTopic queryEventsTopic() {
        return TopicBuilder.name(TOPIC).partitions(1).replicas(1).build();
    }
}
