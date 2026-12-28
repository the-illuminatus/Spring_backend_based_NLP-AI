package com.querypilot.query.job;

import com.querypilot.config.KafkaEventsCondition;
import org.apache.kafka.clients.admin.NewTopic;
import org.springframework.boot.kafka.autoconfigure.KafkaAutoConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Conditional;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.kafka.annotation.EnableKafka;
import org.springframework.kafka.config.TopicBuilder;

/**
 * Kafka setup for the query-lifecycle event stream. Loaded — together with
 * Spring Boot's {@code KafkaAutoConfiguration}, which is excluded by default
 * (see {@code application.yml}) — only when Kafka lifecycle events are enabled:
 * {@code querypilot.events.kafka.enabled=true}, or unset with
 * {@code querypilot.messaging.enabled=true} (see
 * {@link KafkaEventsCondition}). Otherwise none of this exists: no {@code KafkaTemplate}, no producer/consumer factory, no connection
 * attempt.
 *
 * <p>One topic, JSON messages, keyed by {@code jobId}. Single partition /
 * single replica — a local KRaft broker, and it keeps the whole lifecycle
 * globally ordered for the demo.
 */
@Configuration
@Conditional(KafkaEventsCondition.Enabled.class)
@Import(KafkaAutoConfiguration.class)
@EnableKafka
public class QueryEventsKafkaConfig {

    public static final String TOPIC = "query.events";

    @Bean
    public NewTopic queryEventsTopic() {
        return TopicBuilder.name(TOPIC).partitions(1).replicas(1).build();
    }
}
