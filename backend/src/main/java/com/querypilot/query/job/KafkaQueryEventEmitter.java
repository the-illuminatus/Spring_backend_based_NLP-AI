package com.querypilot.query.job;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.querypilot.config.KafkaEventsCondition;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Conditional;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.stereotype.Component;

/**
 * Publishes {@link QueryEvent}s as JSON to the {@code query.events} topic,
 * keyed by {@code jobId} so all events for one query stay ordered within a
 * partition. Active only when {@link com.querypilot.config.KafkaEventsCondition Kafka events are enabled}
 * ({@code querypilot.events.kafka.enabled}, defaulting to
 * {@code querypilot.messaging.enabled}).
 *
 * <p>Send failures are logged and swallowed — they never affect the
 * {@link QueryJob} outcome or the API response.
 */
@Component
@Conditional(KafkaEventsCondition.Enabled.class)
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
