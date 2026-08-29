package com.querypilot.query.job;

/**
 * Emits {@link QueryEvent}s from the query-job flow.
 *
 * <p>Exactly one implementation is active, selected by
 * {@code querypilot.messaging.enabled}:
 * <ul>
 *   <li>{@code false} (default) — {@link NoOpQueryEventEmitter}: does nothing,
 *       no Kafka.</li>
 *   <li>{@code true} — {@link KafkaQueryEventEmitter}: publishes to the
 *       {@code query.events} topic.</li>
 * </ul>
 *
 * <p>Implementations must never throw or block the caller — a publish failure
 * is logged and swallowed. Query-job processing does not depend on event
 * delivery.
 */
public interface QueryEventEmitter {

    void emit(QueryEvent event);
}
