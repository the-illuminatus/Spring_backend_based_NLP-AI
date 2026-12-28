package com.querypilot.config;

import org.apache.kafka.clients.producer.ProducerConfig;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.kafka.core.ConsumerFactory;
import org.springframework.kafka.core.KafkaAdmin;
import org.springframework.kafka.core.ProducerFactory;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestPropertySource;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Phase 3 / M2: with Kafka 4.x clients the default
 * {@code metadata.recovery.strategy} is {@code rebootstrap}. It is set to
 * {@code none} for the admin client used for topic set-up (F-1, fix R-a) and for
 * the producer (KAFKA-1: otherwise events sent during a broker outage are lost).
 * The consumer keeps the client default.
 * Same configuration as {@link BrokerClientSettingsTest}; no broker is
 * contacted.
 */
@SpringBootTest
@ActiveProfiles("test")
@TestPropertySource(properties = {
        "querypilot.messaging.enabled=true",
        "spring.rabbitmq.listener.simple.auto-startup=false",
        "spring.kafka.listener.auto-startup=false",
        "spring.kafka.admin.auto-create=false"
})
class KafkaAdminRecoverySettingsTest {

    @Autowired
    private KafkaAdmin kafkaAdmin;

    @Autowired
    private ProducerFactory<?, ?> kafkaProducerFactory;

    @Autowired
    private ConsumerFactory<?, ?> kafkaConsumerFactory;

    @Test
    void the_admin_client_does_not_rebootstrap() {
        assertThat(kafkaAdmin.getConfigurationProperties())
                .containsEntry("metadata.recovery.strategy", "none");
    }

    /** Parsed by the Kafka client itself, so a misspelt or unsupported key fails here. */
    @Test
    void the_producer_keeps_its_metadata_when_the_broker_is_lost() {
        ProducerConfig effective = new ProducerConfig(kafkaProducerFactory.getConfigurationProperties());

        assertThat(effective.getString("metadata.recovery.strategy")).isEqualTo("none");
    }

    @Test
    void the_consumer_keeps_the_client_default() {
        assertThat(kafkaConsumerFactory.getConfigurationProperties())
                .doesNotContainKey("metadata.recovery.strategy");
    }
}
