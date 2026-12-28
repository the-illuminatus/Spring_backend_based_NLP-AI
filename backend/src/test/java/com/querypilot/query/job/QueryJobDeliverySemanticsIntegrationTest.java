package com.querypilot.query.job;

import com.querypilot.constant.ApplicationConstants;
import com.querypilot.dto.response.QueryExecutionResponse;
import com.querypilot.exception.LLMException;
import com.querypilot.service.QueryService;
import com.rabbitmq.client.Channel;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * Phase 3 / M0: delivery semantics of the shared {@link QueryJobProcessor} and
 * the RabbitMQ consumer, against the real repository (H2):
 * <ul>
 *   <li>at-most-once execution — of concurrent workers, only one can claim a
 *       {@code PENDING} job and run the pipeline;</li>
 *   <li>a duplicate delivery of a finished job is acked and ignored — no
 *       re-run, no events, no dead-lettering;</li>
 *   <li>a redelivery of a job left {@code RUNNING} (worker crash) keeps the
 *       existing Phase 2 semantics: requeue once, then {@code FAILED} + DLQ,
 *       and the pipeline is never run a second time.</li>
 * </ul>
 * The NL2SQL pipeline ({@link QueryService}) and the event emitter are mocked.
 */
@SpringBootTest
@ActiveProfiles("test")
class QueryJobDeliverySemanticsIntegrationTest {

    private static final String OWNER = "owner@querypilot.test";

    @Autowired
    private QueryJobProcessor processor;

    @Autowired
    private QueryJobRepository repository;

    @Autowired
    private PlatformTransactionManager transactionManager;

    @MockitoBean
    private QueryService queryService;

    @MockitoBean
    private QueryEventEmitter eventEmitter;

    @AfterEach
    void cleanUp() {
        repository.deleteAll();
    }

    @Test
    void a_duplicate_delivery_of_a_completed_job_is_acked_and_never_reprocessed() throws Exception {
        stubPipelineSuccess();
        UUID jobId = persistPendingJob();
        QueryJobRabbitConsumer consumer = new QueryJobRabbitConsumer(processor);

        consumer.onQueryCommand(new QueryCommand(jobId, "q"), mock(Channel.class), 1L, false);
        assertThat(status(jobId)).isEqualTo(QueryJobStatus.COMPLETED);
        String resultBefore = repository.findByJobId(jobId).orElseThrow().getResultJson();
        clearInvocations(queryService, eventEmitter);

        Channel channel = mock(Channel.class);
        consumer.onQueryCommand(new QueryCommand(jobId, "q"), channel, 2L, false);

        verify(channel).basicAck(2L, false);
        verify(channel, never()).basicNack(anyLong(), anyBoolean(), anyBoolean());
        verifyNoInteractions(queryService, eventEmitter);
        QueryJob job = repository.findByJobId(jobId).orElseThrow();
        assertThat(job.getStatus()).isEqualTo(QueryJobStatus.COMPLETED);
        assertThat(job.getResultJson()).isEqualTo(resultBefore);
    }

    @Test
    void a_duplicate_delivery_of_a_failed_job_is_acked_and_never_reprocessed() throws Exception {
        when(queryService.executeQuery(any(), any()))
                .thenThrow(new LLMException(ApplicationConstants.LLM_REQUEST_FAILED_MESSAGE));
        UUID jobId = persistPendingJob();
        QueryJobRabbitConsumer consumer = new QueryJobRabbitConsumer(processor);

        consumer.onQueryCommand(new QueryCommand(jobId, "q"), mock(Channel.class), 1L, false);
        assertThat(status(jobId)).isEqualTo(QueryJobStatus.FAILED);
        clearInvocations(queryService, eventEmitter);

        Channel channel = mock(Channel.class);
        consumer.onQueryCommand(new QueryCommand(jobId, "q"), channel, 2L, true);

        verify(channel).basicAck(2L, false);
        verify(channel, never()).basicNack(anyLong(), anyBoolean(), anyBoolean());
        verifyNoInteractions(queryService, eventEmitter);
        QueryJob job = repository.findByJobId(jobId).orElseThrow();
        assertThat(job.getErrorMessage()).isEqualTo(ApplicationConstants.LLM_REQUEST_FAILED_MESSAGE);
    }

    @RepeatedTest(10)
    void of_two_concurrent_workers_only_one_claims_the_job_and_runs_the_pipeline() throws Exception {
        CountDownLatch releasePipeline = new CountDownLatch(1);
        AtomicInteger pipelineRuns = new AtomicInteger();
        when(queryService.executeQuery(any(), any())).thenAnswer(invocation -> {
            pipelineRuns.incrementAndGet();
            releasePipeline.await(5, TimeUnit.SECONDS); // hold the winner inside the pipeline
            return successResponse();
        });
        UUID jobId = persistPendingJob();

        CyclicBarrier start = new CyclicBarrier(2);
        AtomicReference<Throwable> failureA = new AtomicReference<>();
        AtomicReference<Throwable> failureB = new AtomicReference<>();
        Thread a = worker(jobId, start, failureA);
        Thread b = worker(jobId, start, failureB);
        a.start();
        b.start();

        // The loser fails fast on the claim; then let the winner finish.
        waitUntil(() -> failureA.get() != null || failureB.get() != null);
        releasePipeline.countDown();
        a.join(10_000);
        b.join(10_000);

        assertThat(pipelineRuns.get()).as("pipeline executions").isEqualTo(1);
        assertThat(failureA.get() == null ^ failureB.get() == null)
                .as("exactly one worker lost the claim").isTrue();
        Throwable loser = failureA.get() != null ? failureA.get() : failureB.get();
        assertThat(loser).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("RUNNING -> RUNNING");
        assertThat(status(jobId)).isEqualTo(QueryJobStatus.COMPLETED);
    }

    @Test
    void a_redelivered_job_left_running_by_a_crash_is_requeued_once_then_failed_and_dead_lettered()
            throws Exception {
        UUID jobId = persistPendingJob();
        simulateWorkerCrashAfterClaim(jobId);
        QueryJobRabbitConsumer consumer = new QueryJobRabbitConsumer(processor);

        // First (re)delivery without the redelivered flag: requeued once, as before.
        Channel first = mock(Channel.class);
        consumer.onQueryCommand(new QueryCommand(jobId, "q"), first, 5L, false);
        verify(first).basicNack(5L, false, true);
        assertThat(status(jobId)).isEqualTo(QueryJobStatus.RUNNING);

        // Redelivered: marked FAILED with the safe message and dead-lettered.
        Channel second = mock(Channel.class);
        consumer.onQueryCommand(new QueryCommand(jobId, "q"), second, 6L, true);
        verify(second).basicNack(6L, false, false);
        verify(second, never()).basicAck(anyLong(), anyBoolean());

        QueryJob job = repository.findByJobId(jobId).orElseThrow();
        assertThat(job.getStatus()).isEqualTo(QueryJobStatus.FAILED);
        assertThat(job.getErrorMessage()).isEqualTo(ApplicationConstants.QUERY_JOB_PROCESSING_FAILED_MESSAGE);
        verifyNoInteractions(queryService); // the pipeline is never run a second time
        verify(eventEmitter, times(1)).emit(any()); // only the FAILED event
    }

    // --- helpers -------------------------------------------------------------

    private UUID persistPendingJob() {
        UUID jobId = UUID.randomUUID();
        repository.save(QueryJob.builder()
                .jobId(jobId).userEmail(OWNER).question("q").status(QueryJobStatus.PENDING).build());
        return jobId;
    }

    /** The job was claimed (RUNNING) and the worker died before finishing. */
    private void simulateWorkerCrashAfterClaim(UUID jobId) {
        Integer claimed = new TransactionTemplate(transactionManager).execute(status ->
                repository.claimPending(jobId, LocalDateTime.now(), QueryJobStatus.PENDING, QueryJobStatus.RUNNING));
        assertThat(claimed).isEqualTo(1);
    }

    private QueryJobStatus status(UUID jobId) {
        return repository.findByJobId(jobId).orElseThrow().getStatus();
    }

    private void stubPipelineSuccess() {
        when(queryService.executeQuery(any(), any())).thenReturn(successResponse());
    }

    private static QueryExecutionResponse successResponse() {
        return QueryExecutionResponse.builder()
                .sql("SELECT 1").executionTimeMs(1).rowCount(0).columns(List.of()).rows(List.of()).build();
    }

    private Thread worker(UUID jobId, CyclicBarrier start, AtomicReference<Throwable> failure) {
        return new Thread(() -> {
            try {
                start.await(5, TimeUnit.SECONDS);
                processor.process(jobId, "q");
            } catch (Throwable t) {
                failure.set(t);
            }
        });
    }

    private static void waitUntil(java.util.function.BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > deadline) {
                throw new AssertionError("condition not met within 10s");
            }
            Thread.sleep(10);
        }
    }
}
