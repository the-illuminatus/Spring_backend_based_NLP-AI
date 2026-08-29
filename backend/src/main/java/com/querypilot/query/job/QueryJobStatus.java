package com.querypilot.query.job;

import java.util.Set;

/**
 * Lifecycle state of an asynchronous {@link QueryJob}.
 *
 * <p>Legal transitions:
 * <pre>
 *   PENDING  -> RUNNING | FAILED
 *   RUNNING  -> COMPLETED | FAILED
 *   COMPLETED, FAILED -> (terminal)
 * </pre>
 *
 * {@code PENDING -> FAILED} exists only for the case where the job is
 * persisted but never dispatched — the in-process executor rejects the task,
 * or the RabbitMQ publish fails; it is not a path application code takes
 * deliberately.
 */
public enum QueryJobStatus {

    PENDING,
    RUNNING,
    COMPLETED,
    FAILED;

    private static final Set<QueryJobStatus> FROM_PENDING = Set.of(RUNNING, FAILED);
    private static final Set<QueryJobStatus> FROM_RUNNING = Set.of(COMPLETED, FAILED);

    public boolean canTransitionTo(QueryJobStatus target) {
        return switch (this) {
            case PENDING -> FROM_PENDING.contains(target);
            case RUNNING -> FROM_RUNNING.contains(target);
            case COMPLETED, FAILED -> false;
        };
    }

    public boolean isTerminal() {
        return this == COMPLETED || this == FAILED;
    }
}
