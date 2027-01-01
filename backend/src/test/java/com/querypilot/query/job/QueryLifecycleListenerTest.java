package com.querypilot.query.job;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

/**
 * The single Kafka consumer: it records the latest lifecycle event per job and
 * never touches SQL, the LLM, or {@link QueryJob} state.
 */
class QueryLifecycleListenerTest {

    private final ObjectMapper objectMapper = new ObjectMapper().findAndRegisterModules();
    private final QueryLifecycleListener listener = new QueryLifecycleListener(objectMapper);

    private String json(QueryEvent event) throws Exception {
        return objectMapper.writeValueAsString(event);
    }

    @Test
    void consumes_lifecycle_events_and_keeps_the_latest_per_job() throws Exception {
        UUID id = UUID.randomUUID();

        listener.onEvent(json(QueryEvent.requested(id)));
        listener.onEvent(json(QueryEvent.started(id)));
        listener.onEvent(json(QueryEvent.completed(id, 12)));

        assertThat(listener.latestEvent(id)).hasValueSatisfying(event -> {
            assertThat(event.eventType()).isEqualTo(QueryEventType.QUERY_COMPLETED);
            assertThat(event.rowCount()).isEqualTo(12);
        });
    }

    @Test
    void tracks_events_independently_per_job() throws Exception {
        UUID a = UUID.randomUUID();
        UUID b = UUID.randomUUID();

        listener.onEvent(json(QueryEvent.completed(a, 1)));
        listener.onEvent(json(QueryEvent.failed(b, "boom")));

        assertThat(listener.latestEvent(a)).map(QueryEvent::eventType).contains(QueryEventType.QUERY_COMPLETED);
        assertThat(listener.latestEvent(b)).map(QueryEvent::eventType).contains(QueryEventType.QUERY_FAILED);
    }

    @Test
    void ignores_an_unparseable_payload_without_throwing() {
        assertThatCode(() -> listener.onEvent("}{ not json")).doesNotThrowAnyException();
        assertThat(listener.latestEvent(UUID.randomUUID())).isEmpty();
    }
}
