package com.querypilot.query.job;

import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.Test;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertAll;

/**
 * The {@link QueryJob} state machine: only PENDING→RUNNING→(COMPLETED|FAILED)
 * (plus PENDING→FAILED) is permitted, and it is enforced by the entity itself.
 */
class QueryJobStateMachineTest {

    @Test
    void status_allows_only_the_documented_transitions() {
        assertAll(
                () -> assertThat(QueryJobStatus.PENDING.canTransitionTo(QueryJobStatus.RUNNING)).isTrue(),
                () -> assertThat(QueryJobStatus.PENDING.canTransitionTo(QueryJobStatus.FAILED)).isTrue(),
                () -> assertThat(QueryJobStatus.PENDING.canTransitionTo(QueryJobStatus.COMPLETED)).isFalse(),
                () -> assertThat(QueryJobStatus.RUNNING.canTransitionTo(QueryJobStatus.COMPLETED)).isTrue(),
                () -> assertThat(QueryJobStatus.RUNNING.canTransitionTo(QueryJobStatus.FAILED)).isTrue(),
                () -> assertThat(QueryJobStatus.RUNNING.canTransitionTo(QueryJobStatus.PENDING)).isFalse(),
                () -> assertThat(QueryJobStatus.COMPLETED.canTransitionTo(QueryJobStatus.RUNNING)).isFalse(),
                () -> assertThat(QueryJobStatus.COMPLETED.canTransitionTo(QueryJobStatus.FAILED)).isFalse(),
                () -> assertThat(QueryJobStatus.FAILED.canTransitionTo(QueryJobStatus.COMPLETED)).isFalse(),
                () -> assertThat(QueryJobStatus.FAILED.canTransitionTo(QueryJobStatus.RUNNING)).isFalse());
    }

    @Test
    void terminal_states_are_terminal() {
        assertThat(QueryJobStatus.COMPLETED.isTerminal()).isTrue();
        assertThat(QueryJobStatus.FAILED.isTerminal()).isTrue();
        assertThat(QueryJobStatus.PENDING.isTerminal()).isFalse();
        assertThat(QueryJobStatus.RUNNING.isTerminal()).isFalse();
    }

    @Test
    void happy_path_transitions_move_forward_and_stamp_timestamps() {
        QueryJob job = newJob();

        job.markRunning();
        assertThat(job.getStatus()).isEqualTo(QueryJobStatus.RUNNING);
        assertThat(job.getStartedAt()).isNotNull();

        job.markCompleted("{\"rowCount\":0}");
        assertThat(job.getStatus()).isEqualTo(QueryJobStatus.COMPLETED);
        assertThat(job.getResultJson()).isEqualTo("{\"rowCount\":0}");
        assertThat(job.getCompletedAt()).isNotNull();
    }

    @Test
    void running_can_fail() {
        QueryJob job = newJob();
        job.markRunning();

        job.markFailed("The query could not be processed. Please try again.");

        assertThat(job.getStatus()).isEqualTo(QueryJobStatus.FAILED);
        assertThat(job.getErrorMessage()).isEqualTo("The query could not be processed. Please try again.");
    }

    @Test
    void entity_rejects_illegal_transitions() {
        assertRejected(() -> newJob().markCompleted("{}"));                 // PENDING -> COMPLETED

        QueryJob completed = newJob();
        completed.markRunning();
        completed.markCompleted("{}");
        assertRejected(completed::markRunning);                            // COMPLETED -> RUNNING
        assertRejected(() -> completed.markFailed("x"));                   // COMPLETED -> FAILED

        QueryJob running = newJob();
        running.markRunning();
        assertRejected(running::markRunning);                              // RUNNING -> RUNNING
    }

    private static void assertRejected(ThrowingCallable transition) {
        assertThatThrownBy(transition).isInstanceOf(IllegalStateException.class);
    }

    private static QueryJob newJob() {
        return QueryJob.builder()
                .jobId(UUID.randomUUID())
                .userEmail("user@querypilot.test")
                .question("show me everything")
                .status(QueryJobStatus.PENDING)
                .build();
    }
}
