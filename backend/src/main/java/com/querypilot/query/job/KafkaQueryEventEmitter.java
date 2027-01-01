package com.querypilot.query.job;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.stereotype.Component;

/**
 * Publishes {@link QueryEvent}s as JSON to the {@code query.events} topic,
 * keyed by {@code jobId} so all events for one query stay ordered within a
 * partition. Active only when {@code querypilot.messaging.enabled=true}.
 *
 * <p>Send failures are logged and swallowed — they never affect the
 * {@link QueryJob} outcome or the API response.
 */
@Component
@ConditionalOnProperty(prefix = "querypilot.messaging", name = "enabled", havingValue = "true")
public class KafkaQueryEventEmitter implements QueryEventEmitter {

    private static final Logger log = LoggerFactory.getLogger(KafkaQueryEventEmitter.class);

    private final KafkaTemplate<String, String> kafkaTemplate;
    private final ObjectMapper objectMapper;

    public KafkaQueryEventEmitter(KafkaTemplate<String, String> kafkaTemplate, ObjectMapper objectMapper) {
        this.kafkaTemplate = kafkaTemplate;
        this.objectMapper = objectMapper;
    }

    @Override
    public void emit(QueryEvent event) {
        String key = event.jobId().toString();
        try {
            String payload = objectMapper.writeValueAsString(event);
            kafkaTemplate.send(QueryEventsKafkaConfig.TOPIC, key, payload)
                    .whenComplete((result, ex) -> {
                        if (ex != null) {
                            log.error("Failed to publish {} for job {}", event.eventType(), event.jobId(), ex);
                        }
                    });
        } catch (Exception ex) {
            log.error("Failed to publish {} for job {}", event.eventType(), event.jobId(), ex);
        }
    }
}
