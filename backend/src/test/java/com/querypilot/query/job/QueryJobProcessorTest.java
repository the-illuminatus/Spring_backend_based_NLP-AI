package com.querypilot.query.job;

import tools.jackson.databind.json.JsonMapper;
import com.querypilot.constant.ApplicationConstants;
import com.querypilot.dto.response.QueryExecutionResponse;
import com.querypilot.exception.LLMException;
import com.querypilot.service.QueryService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.transaction.PlatformTransactionManager;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * Shared processing core: it runs the existing {@link QueryService} pipeline,
 * maps failures to safe messages, emits lifecycle events after each successful
 * transition, and lets infrastructure failures propagate so the transport can
 * retry / DLQ.
 */
@ExtendWith(MockitoExtension.class)
class QueryJobProcessorTest {

    @Mock
    private QueryJobRepository repository;

    @Mock
    private QueryService queryService;

    @Mock
    private QueryEventEmitter eventEmitter;

    @Mock
    private PlatformTransactionManager transactionManager;

    private QueryJobProcessor processor;

    @BeforeEach
    void setUp() {
        processor = new QueryJobProcessor(repository, queryService, JsonMapper.builder().build(), eventEmitter,
                transactionManager);
    }

    private QueryJob pendingJob(UUID id) {
        return QueryJob.builder()
                .jobId(id).userEmail("user@querypilot.test").question("q").status(QueryJobStatus.PENDING)
                .build();
    }

    /** The atomic claim succeeds: the job moves PENDING → RUNNING, as the database update would. */
    private void claimSucceeds(UUID id, QueryJob job) {
        when(repository.claimPending(eq(id), any(), eq(QueryJobStatus.PENDING), eq(QueryJobStatus.RUNNING)))
                .thenAnswer(invocation -> {
                    job.markRunning();
                    return 1;
                });
    }

    private List<QueryEvent> emittedEvents() {
        ArgumentCaptor<QueryEvent> events = ArgumentCaptor.forClass(QueryEvent.class);
        verify(eventEmitter, atLeastOnce()).emit(events.capture());
        return events.getAllValues();
    }

    @Test
    void completes_the_job_and_emits_started_then_completed() {
        UUID id = UUID.randomUUID();
        QueryJob job = pendingJob(id);
        when(repository.findByJobId(id)).thenReturn(Optional.of(job));
        when(repository.findByJobIdForUpdate(id)).thenReturn(Optional.of(job));
        claimSucceeds(id, job);
        when(queryService.executeQuery(any(), any())).thenReturn(QueryExecutionResponse.builder()
                .sql("SELECT 1").executionTimeMs(2).rowCount(3).columns(List.of()).rows(List.of()).build());

        processor.process(id, "q");

        verify(queryService).executeQuery(any(), eq("user@querypilot.test"));
        assertThat(job.getStatus()).isEqualTo(QueryJobStatus.COMPLETED);
        assertThat(job.getResultJson()).contains("\"sql\":\"SELECT 1\"");

        List<QueryEvent> events = emittedEvents();
        assertThat(events).extracting(QueryEvent::eventType)
                .containsExactly(QueryEventType.QUERY_STARTED, QueryEventType.QUERY_COMPLETED);
        assertThat(events).allSatisfy(e -> assertThat(e.jobId()).isEqualTo(id));
        assertThat(events.get(1).rowCount()).isEqualTo(3);
    }

    @Test
    void a_pipeline_business_failure_marks_failed_and_emits_started_then_failed() {
        UUID id = UUID.randomUUID();
        QueryJob job = pendingJob(id);
        when(repository.findByJobId(id)).thenReturn(Optional.of(job));
        when(repository.findByJobIdForUpdate(id)).thenReturn(Optional.of(job));
        claimSucceeds(id, job);
        when(queryService.executeQuery(any(), any()))
                .thenThrow(new LLMException(ApplicationConstants.LLM_REQUEST_FAILED_MESSAGE));

        processor.process(id, "q");

        assertThat(job.getStatus()).isEqualTo(QueryJobStatus.FAILED);
        assertThat(job.getErrorMessage()).isEqualTo(ApplicationConstants.LLM_REQUEST_FAILED_MESSAGE);

        List<QueryEvent> events = emittedEvents();
        assertThat(events).extracting(QueryEvent::eventType)
                .containsExactly(QueryEventType.QUERY_STARTED, QueryEventType.QUERY_FAILED);
        assertThat(events.get(1).errorMessage()).isEqualTo(ApplicationConstants.LLM_REQUEST_FAILED_MESSAGE);
    }

    @Test
    void an_unexpected_pipeline_error_is_mapped_to_a_generic_message_and_never_leaks() {
        UUID id = UUID.randomUUID();
        QueryJob job = pendingJob(id);
        when(repository.findByJobId(id)).thenReturn(Optional.of(job));
        when(repository.findByJobIdForUpdate(id)).thenReturn(Optional.of(job));
        claimSucceeds(id, job);
        when(queryService.executeQuery(any(), any()))
                .thenThrow(new RuntimeException("datasource url=jdbc://secret password=hunter2"));

        processor.process(id, "q");

        assertThat(job.getStatus()).isEqualTo(QueryJobStatus.FAILED);
        assertThat(job.getErrorMessage())
                .isEqualTo(ApplicationConstants.QUERY_JOB_PROCESSING_FAILED_MESSAGE)
                .doesNotContain("secret")
                .doesNotContain("hunter2");
        assertThat(emittedEvents().get(1).errorMessage())
                .isEqualTo(ApplicationConstants.QUERY_JOB_PROCESSING_FAILED_MESSAGE)
                .doesNotContain("secret")
                .doesNotContain("hunter2");
    }

    @Test
    void an_infrastructure_failure_propagates_and_emits_no_event() {
        UUID id = UUID.randomUUID();
        when(repository.findByJobId(id)).thenReturn(Optional.empty());

        assertThatThrownBy(() -> processor.process(id, "q")).isInstanceOf(IllegalStateException.class);
        verifyNoInteractions(queryService);
        verifyNoInteractions(eventEmitter);
    }

    // --- JOB-1: ownership -------------------------------------------------

    @Test
    void a_job_running_under_another_claim_is_reported_and_left_untouched() {
        UUID id = UUID.randomUUID();
        QueryJob job = pendingJob(id);
        job.markRunning();
        when(repository.findByJobId(id)).thenReturn(Optional.of(job)); // claimPending → 0

        assertThat(processor.process(id, "q")).isEqualTo(QueryJobProcessor.Outcome.HELD_BY_ANOTHER_WORKER);

        assertThat(job.getStatus()).isEqualTo(QueryJobStatus.RUNNING);
        verifyNoInteractions(queryService);
        verifyNoInteractions(eventEmitter);
    }

    @Test
    void a_claimed_job_whose_result_cannot_be_persisted_is_failed_by_its_own_worker() {
        UUID id = UUID.randomUUID();
        QueryJob job = pendingJob(id);
        when(repository.findByJobId(id)).thenReturn(Optional.of(job));
        when(repository.findByJobIdForUpdate(id))
                .thenThrow(new IllegalStateException("database unavailable")) // COMPLETED transition
                .thenReturn(Optional.of(job));                                // FAILED transition
        claimSucceeds(id, job);
        when(queryService.executeQuery(any(), any())).thenReturn(QueryExecutionResponse.builder()
                .sql("SELECT 1").rowCount(0).columns(List.of()).rows(List.of()).build());

        assertThatThrownBy(() -> processor.process(id, "q")).isInstanceOf(ClaimedJobFailedException.class);

        assertThat(job.getStatus()).isEqualTo(QueryJobStatus.FAILED);
        assertThat(job.getErrorMessage()).isEqualTo(ApplicationConstants.QUERY_JOB_PROCESSING_FAILED_MESSAGE);
        assertThat(emittedEvents()).extracting(QueryEvent::eventType)
                .containsExactly(QueryEventType.QUERY_STARTED, QueryEventType.QUERY_FAILED);
    }
}
