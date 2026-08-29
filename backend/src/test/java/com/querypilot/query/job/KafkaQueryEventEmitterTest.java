package com.querypilot.query.job;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.kafka.core.KafkaTemplate;

import java.util.UUID;
import java.util.concurrent.CompletableFuture;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.verify;

/**
 * The Kafka publisher emits each lifecycle event as JSON to {@code query.events}
 * keyed by {@code jobId}.
 */
@ExtendWith(MockitoExtension.class)
class KafkaQueryEventEmitterTest {

    @Mock
    private KafkaTemplate<String, String> kafkaTemplate;

    private final ObjectMapper objectMapper = new ObjectMapper().findAndRegisterModules();

    private KafkaQueryEventEmitter emitter;

    @BeforeEach
    void setUp() {
        lenient().when(kafkaTemplate.send(anyString(), anyString(), anyString()))
                .thenReturn(CompletableFuture.completedFuture(null));
        emitter = new KafkaQueryEventEmitter(kafkaTemplate, objectMapper);
    }

    private String publishedPayloadFor(QueryEvent event, UUID expectedKey) {
        emitter.emit(event);
        ArgumentCaptor<String> key = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<String> payload = ArgumentCaptor.forClass(String.class);
        verify(kafkaTemplate).send(eq("query.events"), key.capture(), payload.capture());
        assertThat(key.getValue()).isEqualTo(expectedKey.toString());
        return payload.getValue();
    }

    @Test
    void emits_query_requested_keyed_by_job_id() {
        UUID id = UUID.randomUUID();
        assertThat(publishedPayloadFor(QueryEvent.requested(id), id))
                .contains("\"eventType\":\"QUERY_REQUESTED\"")
                .contains(id.toString())
                .contains("\"timestamp\"");
    }

    @Test
    void emits_query_started_keyed_by_job_id() {
        UUID id = UUID.randomUUID();
        assertThat(publishedPayloadFor(QueryEvent.started(id), id))
                .contains("\"eventType\":\"QUERY_STARTED\"");
    }

    @Test
    void emits_query_completed_with_row_count() {
        UUID id = UUID.randomUUID();
        assertThat(publishedPayloadFor(QueryEvent.completed(id, 7), id))
                .contains("\"eventType\":\"QUERY_COMPLETED\"")
                .contains("\"rowCount\":7");
    }

    @Test
    void emits_query_failed_with_the_safe_message_only() {
        UUID id = UUID.randomUUID();
        assertThat(publishedPayloadFor(QueryEvent.failed(id, "The query could not be processed. Please try again."), id))
                .contains("\"eventType\":\"QUERY_FAILED\"")
                .contains("The query could not be processed");
    }
}
