package com.querypilot.query.job;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.time.Instant;
import java.util.UUID;

/**
 * A single query-lifecycle event. Serialized as JSON onto the
 * {@code query.events} topic, keyed by {@link #jobId()}.
 *
 * <p>Carries metadata only — never the generated SQL, never query result rows,
 * never credentials or stack traces. {@link #rowCount()} is set on
 * {@code QUERY_COMPLETED}; {@link #errorMessage()} is the safe, user-facing
 * message on {@code QUERY_FAILED}.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record QueryEvent(
        QueryEventType eventType,
        UUID jobId,
        Instant timestamp,
        Integer rowCount,
        String errorMessage) {

    public static QueryEvent requested(UUID jobId) {
        return new QueryEvent(QueryEventType.QUERY_REQUESTED, jobId, Instant.now(), null, null);
    }

    public static QueryEvent started(UUID jobId) {
        return new QueryEvent(QueryEventType.QUERY_STARTED, jobId, Instant.now(), null, null);
    }

    public static QueryEvent completed(UUID jobId, int rowCount) {
        return new QueryEvent(QueryEventType.QUERY_COMPLETED, jobId, Instant.now(), rowCount, null);
    }

    public static QueryEvent failed(UUID jobId, String safeErrorMessage) {
        return new QueryEvent(QueryEventType.QUERY_FAILED, jobId, Instant.now(), null, safeErrorMessage);
    }
}
