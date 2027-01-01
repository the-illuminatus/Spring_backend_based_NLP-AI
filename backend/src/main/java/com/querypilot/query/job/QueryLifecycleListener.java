package com.querypilot.query.job;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.querypilot.config.KafkaEventsCondition;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Conditional;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * The single Kafka consumer for this phase: a lightweight query-lifecycle
 * projection. It consumes {@code query.events}, logs each event, and keeps the
 * most recent event per job in a small bounded in-memory map (useful for
 * debugging / a future read model).
 *
 * <p>Strictly observational — it never runs SQL, calls the LLM, or changes
 * {@link QueryJob} state (that stays entirely with the RabbitMQ worker).
 * Active only when {@link com.querypilot.config.KafkaEventsCondition Kafka events are enabled}
 * ({@code querypilot.events.kafka.enabled}, defaulting to
 * {@code querypilot.messaging.enabled}).
 */
@Component
@Conditional(KafkaEventsCondition.Enabled.class)
public class QueryLifecycleListener {

    private static final Logger log = LoggerFactory.getLogger(QueryLifecycleListener.class);
    private static final int MAX_TRACKED_JOBS = 1_000;

    private final ObjectMapper objectMapper;

    /** jobId -> most recent lifecycle event, bounded LRU. */
    private final Map<UUID, QueryEvent> latestByJob = Collections.synchronizedMap(
            new LinkedHashMap<>(16, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<UUID, QueryEvent> eldest) {
                    return size() > MAX_TRACKED_JOBS;
                }
            });

    public QueryLifecycleListener(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    @KafkaListener(
            topics = QueryEventsKafkaConfig.TOPIC,
            groupId = "${spring.kafka.consumer.group-id:querypilot-lifecycle}")
    public void onEvent(String payload) {
        QueryEvent event;
        try {
            event = objectMapper.readValue(payload, QueryEvent.class);
        } catch (Exception ex) {
            log.warn("Ignoring unparseable query lifecycle event: {}", ex.getMessage());
            return;
        }

        latestByJob.put(event.jobId(), event);
        log.info("Query lifecycle: {} job={} at {}{}",
                event.eventType(), event.jobId(), event.timestamp(),
                event.errorMessage() != null ? " (" + event.errorMessage() + ")" : "");
    }

    /** Most recent lifecycle event seen for a job, if still tracked. */
    public Optional<QueryEvent> latestEvent(UUID jobId) {
        return Optional.ofNullable(latestByJob.get(jobId));
    }
}
