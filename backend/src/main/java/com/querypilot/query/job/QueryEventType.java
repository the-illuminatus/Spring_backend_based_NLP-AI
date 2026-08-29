package com.querypilot.query.job;

/**
 * Lifecycle event emitted to the {@code query.events} Kafka topic as an
 * asynchronous {@link QueryJob} progresses. Observational only — consumers of
 * these events never run SQL, call the LLM, or drive job state.
 */
public enum QueryEventType {

    QUERY_REQUESTED,
    QUERY_STARTED,
    QUERY_COMPLETED,
    QUERY_FAILED
}
