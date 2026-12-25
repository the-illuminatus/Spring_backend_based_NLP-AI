package com.querypilot.config;

import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Resolution rule of the Kafka lifecycle-events switch: an explicit
 * {@code querypilot.events.kafka.enabled} wins; unset, it follows
 * {@code querypilot.messaging.enabled}; both unset → disabled.
 */
class KafkaEventsConditionTest {

    @Test
    void both_unset_means_disabled() {
        assertThat(KafkaEventsCondition.isEnabled(new MockEnvironment())).isFalse();
    }

    @Test
    void unset_follows_the_messaging_switch() {
        assertThat(KafkaEventsCondition.isEnabled(env("querypilot.messaging.enabled", "true"))).isTrue();
        assertThat(KafkaEventsCondition.isEnabled(env("querypilot.messaging.enabled", "false"))).isFalse();
    }

    @Test
    void an_explicit_value_wins_over_the_messaging_switch() {
        assertThat(KafkaEventsCondition.isEnabled(env("querypilot.messaging.enabled", "true")
                .withProperty("querypilot.events.kafka.enabled", "false"))).isFalse();
        assertThat(KafkaEventsCondition.isEnabled(env("querypilot.messaging.enabled", "false")
                .withProperty("querypilot.events.kafka.enabled", "true"))).isTrue();
    }

    @Test
    void the_application_yml_placeholder_default_resolves_to_the_messaging_switch() {
        String placeholder = "${QUERYPILOT_EVENTS_KAFKA_ENABLED:${querypilot.messaging.enabled:false}}";
        assertThat(KafkaEventsCondition.isEnabled(env("querypilot.messaging.enabled", "true")
                .withProperty("querypilot.events.kafka.enabled", placeholder))).isTrue();
        assertThat(KafkaEventsCondition.isEnabled(env("querypilot.messaging.enabled", "false")
                .withProperty("querypilot.events.kafka.enabled", placeholder))).isFalse();
        assertThat(KafkaEventsCondition.isEnabled(new MockEnvironment()
                .withProperty("querypilot.events.kafka.enabled", placeholder))).isFalse();
    }

    private static MockEnvironment env(String key, String value) {
        return new MockEnvironment().withProperty(key, value);
    }
}
