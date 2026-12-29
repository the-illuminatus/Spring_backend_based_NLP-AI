package com.querypilot.query.job;

import com.querypilot.constant.ApplicationConstants;
import com.querypilot.dto.response.QueryExecutionResponse;
import com.querypilot.exception.LLMException;
import com.querypilot.service.QueryService;
import com.rabbitmq.client.Channel;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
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
 *   <li>a duplicate or redelivery while the first worker is still
 *       {@code RUNNING} never changes the job (JOB-1);</li>
 *   <li>a job left {@code RUNNING} by a crash still ends {@code FAILED} + DLQ,
 *       once the recheck period is over, and the pipeline is never run a
 *       second time.</li>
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

    /** Stands in for the broker's delay queue; the "period" is two rechecks. */
    private final QueryJobRecheckPublisher recheckPublisher = mock(QueryJobRecheckPublisher.class);

    @BeforeEach
    void recheckPeriod() {
        when(recheckPublisher.isExhausted(anyInt())).thenAnswer(call -> call.<Integer>getArgument(0) >= 2);
    }

    @AfterEach
    void cleanUp() {
        repository.deleteAll();
    }

    @Test
    void a_duplicate_delivery_of_a_completed_job_is_acked_and_never_reprocessed() throws Exception {
        stubPipelineSuccess();
        UUID jobId = persistPendingJob();
        QueryJobRabbitConsumer consumer = new QueryJobRabbitConsumer(processor, recheckPublisher);

        consumer.onQueryCommand(new QueryCommand(jobId, "q"), mock(Channel.class), 1L, false, null);
        assertThat(status(jobId)).isEqualTo(QueryJobStatus.COMPLETED);
        String resultBefore = repository.findByJobId(jobId).orElseThrow().getResultJson();
        clearInvocations(queryService, eventEmitter);

        Channel channel = mock(Channel.class);
        consumer.onQueryCommand(new QueryCommand(jobId, "q"), channel, 2L, false, null);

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
        QueryJobRabbitConsumer consumer = new QueryJobRabbitConsumer(processor, recheckPublisher);

        consumer.onQueryCommand(new QueryCommand(jobId, "q"), mock(Channel.class), 1L, false, null);
        assertThat(status(jobId)).isEqualTo(QueryJobStatus.FAILED);
        clearInvocations(queryService, eventEmitter);

        Channel channel = mock(Channel.class);
        consumer.onQueryCommand(new QueryCommand(jobId, "q"), channel, 2L, true, null);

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
        List<QueryJobProcessor.Outcome> outcomes = new CopyOnWriteArrayList<>();
        AtomicReference<Throwable> failure = new AtomicReference<>();
        Thread a = worker(jobId, start, outcomes, failure);
        Thread b = worker(jobId, start, outcomes, failure);
        a.start();
        b.start();

        // The loser returns at once, without an error; then let the winner finish.
        waitUntil(() -> !outcomes.isEmpty() || failure.get() != null);
        assertThat(outcomes).containsExactly(QueryJobProcessor.Outcome.HELD_BY_ANOTHER_WORKER);
        assertThat(status(jobId)).isEqualTo(QueryJobStatus.RUNNING);
        releasePipeline.countDown();
        a.join(10_000);
        b.join(10_000);

        assertThat(failure.get()).isNull();
        assertThat(pipelineRuns.get()).as("pipeline executions").isEqualTo(1);
        assertThat(outcomes).containsExactly(
                QueryJobProcessor.Outcome.HELD_BY_ANOTHER_WORKER, QueryJobProcessor.Outcome.FINISHED);
        assertThat(status(jobId)).isEqualTo(QueryJobStatus.COMPLETED);
    }

    /** JOB-1: before the fix the job ended FAILED and the first worker's result was lost. */
    @ParameterizedTest(name = "redelivered flag = {0}")
    @ValueSource(booleans = {false, true})
    void a_second_delivery_while_the_first_worker_is_running_does_not_affect_the_job(boolean redelivered)
            throws Exception {
        CountDownLatch inPipeline = new CountDownLatch(1);
        CountDownLatch releasePipeline = new CountDownLatch(1);
        when(queryService.executeQuery(any(), any())).thenAnswer(invocation -> {
            inPipeline.countDown();
            releasePipeline.await(10, TimeUnit.SECONDS);
            return successResponse();
        });
        UUID jobId = persistPendingJob();
        QueryCommand command = new QueryCommand(jobId, "q");
        QueryJobRabbitConsumer consumer = new QueryJobRabbitConsumer(processor, recheckPublisher);

        Channel original = mock(Channel.class);
        Thread first = new Thread(() -> {
            try {
                consumer.onQueryCommand(command, original, 1L, false, null);
            } catch (Exception ex) {
                throw new IllegalStateException(ex);
            }
        });
        first.start();
        assertThat(inPipeline.await(10, TimeUnit.SECONDS)).isTrue();

        // The same delivery twice: a second attempt used to mark the job FAILED.
        Channel duplicate = mock(Channel.class);
        consumer.onQueryCommand(command, duplicate, 2L, redelivered, null);
        consumer.onQueryCommand(command, duplicate, 3L, redelivered, 1);
        verify(recheckPublisher).park(command, 1);
        verify(recheckPublisher).park(command, 2);
        verify(duplicate, never()).basicNack(anyLong(), anyBoolean(), anyBoolean());
        assertThat(status(jobId)).isEqualTo(QueryJobStatus.RUNNING);

        releasePipeline.countDown();
        first.join(10_000);
        verify(original).basicAck(1L, false);

        // The parked copy comes back after the job finished: ignored.
        consumer.onQueryCommand(command, duplicate, 4L, false, 2);
        verify(duplicate).basicAck(4L, false);

        QueryJob job = repository.findByJobId(jobId).orElseThrow();
        assertThat(job.getStatus()).isEqualTo(QueryJobStatus.COMPLETED);
        assertThat(job.getResultJson()).contains("SELECT 1");
        assertThat(job.getErrorMessage()).isNull();
        verify(queryService, times(1)).executeQuery(any(), any());
        verify(eventEmitter, times(2)).emit(any()); // STARTED, COMPLETED — no FAILED
    }

    @Test
    void a_job_left_running_by_a_crash_is_rechecked_then_failed_and_dead_lettered() throws Exception {
        UUID jobId = persistPendingJob();
        simulateWorkerCrashAfterClaim(jobId);
        QueryCommand command = new QueryCommand(jobId, "q");
        QueryJobRabbitConsumer consumer = new QueryJobRabbitConsumer(processor, recheckPublisher);

        // Within the recheck period the worker might still be alive: parked, job untouched.
        Channel first = mock(Channel.class);
        consumer.onQueryCommand(command, first, 5L, true, null);
        verify(recheckPublisher).park(command, 1);
        verify(first).basicAck(5L, false);
        assertThat(status(jobId)).isEqualTo(QueryJobStatus.RUNNING);

        // Period over: marked FAILED with the safe message and dead-lettered.
        Channel last = mock(Channel.class);
        consumer.onQueryCommand(command, last, 6L, false, 2);
        verify(last).basicNack(6L, false, false);
        verify(last, never()).basicAck(anyLong(), anyBoolean());

        QueryJob job = repository.findByJobId(jobId).orElseThrow();
        assertThat(job.getStatus()).isEqualTo(QueryJobStatus.FAILED);
        assertThat(job.getErrorMessage()).isEqualTo(ApplicationConstants.QUERY_JOB_PROCESSING_FAILED_MESSAGE);
        verifyNoInteractions(queryService); // the pipeline is never run a second time
        verify(eventEmitter, times(1)).emit(any()); // only the FAILED event
    }

    @Test
    void a_caller_without_the_claim_cannot_fail_a_running_job() {
        UUID jobId = persistPendingJob();
        simulateWorkerCrashAfterClaim(jobId);

        processor.failQuietly(jobId, "x");

        assertThat(status(jobId)).isEqualTo(QueryJobStatus.RUNNING);
        verifyNoInteractions(eventEmitter);
    }

    @Test
    void a_late_worker_cannot_overwrite_a_job_already_failed_as_abandoned() {
        UUID jobId = persistPendingJob();
        when(queryService.executeQuery(any(), any())).thenAnswer(invocation -> {
            assertThat(processor.failAbandoned(jobId, "abandoned")).isTrue();
            return successResponse();
        });

        assertThat(processor.process(jobId, "q")).isEqualTo(QueryJobProcessor.Outcome.FINISHED);

        QueryJob job = repository.findByJobId(jobId).orElseThrow();
        assertThat(job.getStatus()).isEqualTo(QueryJobStatus.FAILED);
        assertThat(job.getErrorMessage()).isEqualTo("abandoned");
        assertThat(job.getResultJson()).isNull();
        verify(eventEmitter, times(2)).emit(any()); // STARTED, FAILED — no COMPLETED
    }

    /** Terminal transitions racing on one job: exactly one wins and is never overwritten. */
    @RepeatedTest(20)
    void of_concurrent_terminal_transitions_exactly_one_wins() throws Exception {
        UUID jobId = persistPendingJob();
        simulateWorkerCrashAfterClaim(jobId);
        int callers = 4;
        CyclicBarrier start = new CyclicBarrier(callers);
        List<String> winners = new CopyOnWriteArrayList<>();
        Thread[] threads = new Thread[callers];
        for (int i = 0; i < callers; i++) {
            String message = "caller-" + i;
            threads[i] = new Thread(() -> {
                try {
                    start.await(5, TimeUnit.SECONDS);
                    if (processor.failAbandoned(jobId, message)) {
                        winners.add(message);
                    }
                } catch (Exception ex) {
                    winners.add("error: " + ex);
                }
            });
            threads[i].start();
        }
        for (Thread thread : threads) {
            thread.join(10_000);
        }

        assertThat(winners).hasSize(1);
        assertThat(repository.findByJobId(jobId).orElseThrow().getErrorMessage()).isEqualTo(winners.get(0));
        verify(eventEmitter, times(1)).emit(any());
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

    private Thread worker(UUID jobId, CyclicBarrier start, List<QueryJobProcessor.Outcome> outcomes,
                          AtomicReference<Throwable> failure) {
        return new Thread(() -> {
            try {
                start.await(5, TimeUnit.SECONDS);
                outcomes.add(processor.process(jobId, "q"));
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
