package com.querypilot.config;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The Phase 2 messaging switch must default to disabled — i.e. V1 baseline
 * mode — with no configuration present.
 */
class MessagingPropertiesTest {

    @Test
    void defaults_to_disabled_for_v1_baseline_mode() {
        assertThat(new MessagingProperties().isEnabled()).isFalse();
    }
}
