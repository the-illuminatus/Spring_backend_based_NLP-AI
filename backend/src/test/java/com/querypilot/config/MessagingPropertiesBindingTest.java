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
 */
@SpringBootTest
@ActiveProfiles("test")
@TestPropertySource(properties = "querypilot.messaging.enabled=true")
class MessagingPropertiesBindingTest {

    @Autowired
    private MessagingProperties messagingProperties;

    @Test
    void enabled_flag_binds_from_configuration() {
        assertThat(messagingProperties.isEnabled()).isTrue();
    }
}
