package com.querypilot.query.job;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/**
 * Active in baseline mode ({@code querypilot.messaging.enabled} false or
 * absent). No Kafka producer, no connection — lifecycle events are simply not
 * published. Keeps {@link QueryJobProcessor} and {@link QueryJobServiceImpl}
 * transport-agnostic.
 */
@Component
@ConditionalOnProperty(prefix = "querypilot.messaging", name = "enabled", havingValue = "false", matchIfMissing = true)
public class NoOpQueryEventEmitter implements QueryEventEmitter {

    private static final Logger log = LoggerFactory.getLogger(NoOpQueryEventEmitter.class);

    @Override
    public void emit(QueryEvent event) {
        log.trace("Messaging disabled; not publishing {} for job {}", event.eventType(), event.jobId());
    }
}
