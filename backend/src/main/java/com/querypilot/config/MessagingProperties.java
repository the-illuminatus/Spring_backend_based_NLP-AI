package com.querypilot.config;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.context.annotation.Configuration;

/**
 * Binds the Phase 2 messaging-transport switch from {@code application.yml}
 * (prefix {@code querypilot.messaging}).
 * <p>
 * This is the single activation switch for the Phase 2 async transport. The V1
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
 *       {@link com.querypilot.query.job.QueryJobRabbitConsumer}) and publishes
 *       lifecycle events to Kafka
 *       ({@link com.querypilot.query.job.KafkaQueryEventEmitter} /
 *       {@link com.querypilot.query.job.QueryLifecycleListener}). Requires a
 *       running RabbitMQ and Kafka.</li>
 * </ul>
 * Every messaging component is gated on this flag with
 * {@code @ConditionalOnProperty(prefix = "querypilot.messaging", name = "enabled")}.
 * See {@code docs/architecture/phase-2.md}.
 */
@Getter
@Setter
@Configuration
@ConfigurationProperties(prefix = "querypilot.messaging")
public class MessagingProperties {

    /**
     * Whether the Phase 2 async transport uses message brokers (RabbitMQ +
     * Kafka) instead of the in-process executor.
     * <p>
     * Default {@code false}. Override with the
     * {@code QUERYPILOT_MESSAGING_ENABLED} environment variable.
     */
    private boolean enabled = false;
}
