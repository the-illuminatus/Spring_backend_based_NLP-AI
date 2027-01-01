package com.querypilot.query.job;

import com.querypilot.dto.response.LLMResponse;
import com.querypilot.dto.response.PromptResponse;
import com.querypilot.dto.response.QueryExecutionResponse;
import com.querypilot.entity.QueryHistory;
import com.querypilot.entity.QueryStatus;
import com.querypilot.client.LLMClient;
import com.querypilot.repository.QueryHistoryRepository;
import com.querypilot.service.PromptService;
import com.querypilot.service.QueryExecutionService;
import com.rabbitmq.client.Channel;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.ActiveProfiles;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Phase 3 / M0: a query job processed on a worker thread that has <b>no</b>
 * Spring Security context — exactly the situation of a RabbitMQ listener
 * thread — must still complete and record query history for the job's owner.
 *
 * <p>Unlike {@code QueryJobLifecycleIntegrationTest}, the real
 * {@code QueryServiceImpl} and {@code QueryHistoryServiceImpl} run here; only
 * the external edges (prompt building, the LLM, SQL execution) are mocked. The
 * owner must come from the persisted job, never from a security context.
 */
@SpringBootTest
@ActiveProfiles("test")
class QueryJobWorkerOwnershipIntegrationTest {

    private static final String OWNER = "owner@querypilot.test";
    private static final String SQL = "SELECT 1";

    @Autowired
    private QueryJobProcessor processor;

    @Autowired
    private QueryJobRepository queryJobRepository;

    @Autowired
    private QueryHistoryRepository queryHistoryRepository;

    @MockitoBean
    private PromptService promptService;

    @MockitoBean
    private LLMClient llmClient;

    @MockitoBean
    private QueryExecutionService queryExecutionService;

    @BeforeEach
    void stubPipelineEdges() {
        when(promptService.buildPrompt(any())).thenReturn(PromptResponse.builder().prompt("prompt").build());
        when(llmClient.generate(any())).thenReturn(LLMResponse.builder().content(SQL).build());
        when(queryExecutionService.execute(SQL)).thenReturn(QueryExecutionResponse.builder()
                .sql(SQL).executionTimeMs(3).rowCount(1)
                .columns(List.of("one")).rows(List.of(Map.of("one", 1)))
                .build());
    }

    @AfterEach
    void cleanUp() {
        SecurityContextHolder.clearContext();
        queryHistoryRepository.deleteAll();
        queryJobRepository.deleteAll();
    }

    @Test
    void a_job_processed_without_a_security_context_completes_and_records_history_for_its_owner()
            throws Exception {
        UUID jobId = persistPendingJob();

        runOnFreshThread(() -> processor.process(jobId, "how many?"));

        QueryJob job = queryJobRepository.findByJobId(jobId).orElseThrow();
        assertThat(job.getStatus())
                .as("job status (error message: %s)", job.getErrorMessage())
                .isEqualTo(QueryJobStatus.COMPLETED);

        List<QueryHistory> history = queryHistoryRepository.findByUserEmailOrderByExecutedAtDesc(OWNER);
        assertThat(history).hasSize(1);
        assertThat(history.get(0).getQuestion()).isEqualTo("how many?");
        assertThat(history.get(0).getGeneratedSql()).isEqualTo(SQL);
        assertThat(history.get(0).getStatus()).isEqualTo(QueryStatus.SUCCESS);
    }

    @Test
    void the_rabbit_consumer_acks_a_job_processed_without_a_security_context() throws Exception {
        UUID jobId = persistPendingJob();
        QueryJobRabbitConsumer consumer = new QueryJobRabbitConsumer(processor, mock(QueryJobRecheckPublisher.class));
        Channel channel = mock(Channel.class);

        runOnFreshThread(() -> {
            try {
                consumer.onQueryCommand(new QueryCommand(jobId, "how many?"), channel, 11L, false, null);
            } catch (java.io.IOException e) {
                throw new IllegalStateException(e);
            }
        });

        verify(channel).basicAck(11L, false);
        verify(channel, never()).basicNack(anyLong(), anyBoolean(), anyBoolean());
        assertThat(queryJobRepository.findByJobId(jobId).orElseThrow().getStatus())
                .isEqualTo(QueryJobStatus.COMPLETED);
        assertThat(queryHistoryRepository.findByUserEmailOrderByExecutedAtDesc(OWNER)).hasSize(1);
    }

    @Test
    void processing_leaves_no_authentication_on_the_worker_thread() throws Exception {
        UUID jobId = persistPendingJob();
        AtomicReference<Authentication> afterwards = new AtomicReference<>();

        runOnFreshThread(() -> {
            processor.process(jobId, "how many?");
            afterwards.set(SecurityContextHolder.getContext().getAuthentication());
        });

        assertThat(afterwards.get()).isNull();
    }

    // --- helpers -------------------------------------------------------------

    private UUID persistPendingJob() {
        UUID jobId = UUID.randomUUID();
        queryJobRepository.save(QueryJob.builder()
                .jobId(jobId)
                .userEmail(OWNER)
                .question("how many?")
                .status(QueryJobStatus.PENDING)
                .build());
        return jobId;
    }

    /**
     * Runs the action on a brand-new thread whose {@code SecurityContextHolder}
     * is empty, as on a RabbitMQ listener-container thread, and rethrows any
     * failure on the test thread.
     */
    private void runOnFreshThread(Runnable action) throws InterruptedException {
        AtomicReference<Throwable> failure = new AtomicReference<>();
        Thread worker = new Thread(() -> {
            SecurityContextHolder.clearContext();
            try {
                action.run();
            } catch (Throwable t) {
                failure.set(t);
            }
        }, "m0-worker-without-security-context");
        worker.start();
        worker.join(10_000);
        assertThat(worker.isAlive()).as("worker finished").isFalse();
        if (failure.get() != null) {
            throw new AssertionError("worker thread failed", failure.get());
        }
    }
}
