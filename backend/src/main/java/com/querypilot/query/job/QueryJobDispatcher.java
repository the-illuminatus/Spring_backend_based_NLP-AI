package com.querypilot.query.job;

import java.util.UUID;

/**
 * Hands a persisted {@code PENDING} {@link QueryJob} off for processing.
 *
 * <p>Exactly one implementation is active, selected by
 * {@code querypilot.messaging.enabled}:
 * <ul>
 *   <li>{@code false} (default) — {@link InProcessQueryJobDispatcher}, a bounded
 *       in-process executor.</li>
 *   <li>{@code true} — {@link RabbitQueryJobDispatcher}, publishing a
 *       {@link QueryCommand} to RabbitMQ.</li>
 * </ul>
 * Implementations must not throw for a routine dispatch failure — they mark the
 * job {@code FAILED} instead, so the request thread always returns 202.
 */
public interface QueryJobDispatcher {

    void dispatch(UUID jobId, String question);
}
