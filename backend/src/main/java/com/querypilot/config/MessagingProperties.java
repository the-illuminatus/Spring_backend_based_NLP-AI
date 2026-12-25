package com.querypilot.config;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.context.annotation.Configuration;

/**
 * Binds the Phase 2 messaging-transport switch from {@code application.yml}
 * (prefix {@code querypilot.messaging}).
 * <p>
 * This is the activation switch for the Phase 2 async job transport. The V1
 * synchronous endpoint {@code POST /api/v1/query/generate} is unaffected either
 * way.
 * <ul>
 *   <li>{@code false} (default) — the asynchronous {@code POST /api/v1/queries}
 *       API runs on a bounded in-process executor
 *       ({@link com.querypilot.query.job.InProcessQueryJobDispatcher}); no
 *       message broker is contacted. RabbitMQ and Kafka auto-configuration are
 *       excluded, so no connection factory is even created.</li>
 *   <li>{@code true} — the same API dispatches work over RabbitMQ
 *       ({@link com.querypilot.query.job.RabbitQueryJobDispatcher} /
 *       {@link com.querypilot.query.job.QueryJobRabbitConsumer}). Requires a
 *       running RabbitMQ.</li>
 * </ul>
 * The RabbitMQ and in-process components are gated on this flag with
 * {@code @ConditionalOnProperty(prefix = "querypilot.messaging", name = "enabled")}.
 * <p>
 * Kafka lifecycle events ({@link com.querypilot.query.job.KafkaQueryEventEmitter} /
 * {@link com.querypilot.query.job.QueryLifecycleListener}) have their own
 * switch since Phase 3 / M0, {@code querypilot.events.kafka.enabled}; when it
 * is unset it follows this flag, so by default one switch still turns on both
 * brokers. See {@link KafkaEventsCondition} and
 * {@code docs/architecture/phase-2.md}.
 */
@Getter
@Setter
@Configuration
@ConfigurationProperties(prefix = "querypilot.messaging")
public class MessagingProperties {

    /**
     * Whether the Phase 2 async transport uses RabbitMQ instead of the
     * in-process executor (and, by default, whether Kafka events are on).
     * <p>
     * Default {@code false}. Override with the
     * {@code QUERYPILOT_MESSAGING_ENABLED} environment variable.
     */
    private boolean enabled = false;
}
