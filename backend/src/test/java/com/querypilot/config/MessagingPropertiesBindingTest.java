package com.querypilot.config;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestPropertySource;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Verifies {@code querypilot.messaging.enabled} binds into
 * {@link MessagingProperties} from configuration. The default (disabled) case
 * is covered by {@link MessagingPropertiesTest} and by the application starting
 * normally in every other {@code @SpringBootTest}.
 *
 * <p>{@code enabled=true} activates the RabbitMQ wiring; the listener container
 * is kept from starting here since no broker is running under test. Full
 * enabled/disabled bean wiring is covered by
 * {@code com.querypilot.query.job.MessagingDispatchWiringTest}.
 */
@SpringBootTest
@ActiveProfiles("test")
@TestPropertySource(properties = {
        "querypilot.messaging.enabled=true",
        "spring.rabbitmq.listener.simple.auto-startup=false",
        "spring.kafka.listener.auto-startup=false",
        "spring.kafka.admin.auto-create=false"
})
class MessagingPropertiesBindingTest {

    @Autowired
    private MessagingProperties messagingProperties;

    @Test
    void enabled_flag_binds_from_configuration() {
        assertThat(messagingProperties.isEnabled()).isTrue();
    }
}
