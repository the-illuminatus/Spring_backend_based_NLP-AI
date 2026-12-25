package com.querypilot.config;

import org.junit.jupiter.api.Test;
import org.springframework.amqp.core.AcknowledgeMode;
import org.springframework.amqp.rabbit.config.RabbitListenerConfigUtils;
import org.springframework.amqp.rabbit.listener.MessageListenerContainer;
import org.springframework.amqp.rabbit.listener.RabbitListenerEndpointRegistry;
import org.springframework.amqp.rabbit.listener.SimpleMessageListenerContainer;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.kafka.core.ProducerFactory;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.Collection;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Phase 3 / M0: the broker client settings from {@code application.yml} reach
 * the real client objects:
 * <ul>
 *   <li>the query-job RabbitMQ listener container takes one unacknowledged
 *       message at a time (prefetch 1), runs 1–2 consumers, and keeps
 *       {@code MANUAL} acknowledgement;</li>
 *   <li>the Kafka producer blocks at most 5 s when Kafka is unavailable
 *       ({@code max.block.ms}).</li>
 * </ul>
 * Uses the same configuration as {@link MessagingPropertiesBindingTest} (so
 * the test context is shared); no broker is contacted — listeners are not
 * started.
 */
@SpringBootTest
@ActiveProfiles("test")
@TestPropertySource(properties = {
        "querypilot.messaging.enabled=true",
        "spring.rabbitmq.listener.simple.auto-startup=false",
        "spring.kafka.listener.auto-startup=false",
        "spring.kafka.admin.auto-create=false"
})
class BrokerClientSettingsTest {

    @Autowired
    @Qualifier(RabbitListenerConfigUtils.RABBIT_LISTENER_ENDPOINT_REGISTRY_BEAN_NAME)
    private RabbitListenerEndpointRegistry rabbitListenerRegistry;

    @Autowired
    private ProducerFactory<?, ?> kafkaProducerFactory;

    @Test
    void the_query_job_listener_takes_one_message_at_a_time_with_one_to_two_consumers() {
        Collection<MessageListenerContainer> containers = rabbitListenerRegistry.getListenerContainers();
        assertThat(containers).hasSize(1);
        assertThat(containers.iterator().next()).isInstanceOf(SimpleMessageListenerContainer.class);
        SimpleMessageListenerContainer container = (SimpleMessageListenerContainer) containers.iterator().next();

        assertThat(container.getQueueNames()).containsExactly("query.process");
        assertThat(ReflectionTestUtils.getField(container, "prefetchCount")).isEqualTo(1);
        assertThat(ReflectionTestUtils.getField(container, "concurrentConsumers")).isEqualTo(1);
        assertThat(ReflectionTestUtils.getField(container, "maxConcurrentConsumers")).isEqualTo(2);
        assertThat(container.getAcknowledgeMode()).isEqualTo(AcknowledgeMode.MANUAL);
    }

    @Test
    void the_kafka_producer_blocks_for_at_most_five_seconds_when_kafka_is_unavailable() {
        Object maxBlockMs = kafkaProducerFactory.getConfigurationProperties().get("max.block.ms");
        assertThat(maxBlockMs).isNotNull();
        assertThat(String.valueOf(maxBlockMs)).isEqualTo("5000");
    }
}
