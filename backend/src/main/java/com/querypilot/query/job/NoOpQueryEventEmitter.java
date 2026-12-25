package com.querypilot.query.job;

import com.querypilot.config.KafkaEventsCondition;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Conditional;
import org.springframework.stereotype.Component;

/**
 * Active whenever Kafka lifecycle events are disabled
 * ({@code querypilot.events.kafka.enabled=false}, or unset with
 * {@code querypilot.messaging.enabled} false or absent) — in baseline mode, and
 * in RabbitMQ-only mode. No Kafka producer, no connection — lifecycle events are simply not
 * published. Keeps {@link QueryJobProcessor} and {@link QueryJobServiceImpl}
 * transport-agnostic.
 */
@Component
@Conditional(KafkaEventsCondition.Disabled.class)
public class NoOpQueryEventEmitter implements QueryEventEmitter {

    private static final Logger log = LoggerFactory.getLogger(NoOpQueryEventEmitter.class);

    @Override
    public void emit(QueryEvent event) {
        log.trace("Messaging disabled; not publishing {} for job {}", event.eventType(), event.jobId());
    }
}
