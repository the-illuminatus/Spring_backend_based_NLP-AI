package com.querypilot.config;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.context.annotation.Configuration;

/**
 * Binds Phase 2 messaging activation from {@code application.yml} (prefix
 * {@code querypilot.messaging}).
 * <p>
 * This is the single activation switch for the Phase 2 event-driven path. It
 * defaults to {@code false}, which is <b>V1 baseline mode</b>: synchronous
 * NL2SQL only, no message broker, no extra infrastructure.
 * <p>
 * Nothing reads this flag yet. It exists so that the future asynchronous
 * components (query jobs, RabbitMQ dispatch, Kafka lifecycle events, SSE) can
 * be gated behind
 * {@code @ConditionalOnProperty(prefix = "querypilot.messaging", name = "enabled", havingValue = "true")}
 * without ever being loaded — or attempting a broker connection — in V1
 * baseline mode. See {@code docs/architecture/phase-2.md}.
 */
@Getter
@Setter
@Configuration
@ConfigurationProperties(prefix = "querypilot.messaging")
public class MessagingProperties {

    /**
     * Whether the Phase 2 asynchronous / event-driven path is active.
     * <p>
     * Default {@code false} (V1 baseline mode). Override with the
     * {@code QUERYPILOT_MESSAGING_ENABLED} environment variable. Phase 2 is not
     * implemented yet, so setting this to {@code true} currently has no effect.
     */
    private boolean enabled = false;
}
