package com.querypilot.query.job;

import com.querypilot.dto.response.QueryExecutionResponse;
import com.querypilot.dto.response.QueryJobAcceptedResponse;
import com.querypilot.dto.response.QueryJobResponse;
import com.querypilot.exception.LLMException;
import com.querypilot.exception.ResourceNotFoundException;
import com.querypilot.service.QueryService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.ActiveProfiles;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.BooleanSupplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

/**
 * End-to-end lifecycle of an in-process query job against a real repository and
 * the real {@code queryJobExecutor}. The NL2SQL pipeline ({@link QueryService})
 * is mocked — this test is about the job machinery, not Gemini or PostgreSQL.
 */
@SpringBootTest
@ActiveProfiles("test")
class QueryJobLifecycleIntegrationTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(10);

    @Autowired
    private QueryJobService queryJobService;

    @Autowired
    private QueryJobRepository queryJobRepository;

    @MockitoBean
    private QueryService queryService;

    @AfterEach
    void cleanUp() {
        SecurityContextHolder.clearContext();
        queryJobRepository.deleteAll();
    }

    @Test
    void submit_persists_a_pending_job_owned_by_the_current_user() {
        when(queryService.executeQuery(any(), any())).thenReturn(QueryExecutionResponse.builder()
                .sql("SELECT count(*) FROM customers").executionTimeMs(1).rowCount(0)
                .columns(List.of()).rows(List.of()).build());

        QueryJobAcceptedResponse accepted = asUser("alice@querypilot.test",
                () -> queryJobService.submit("count the customers"));

        // The response the client receives is synchronously PENDING.
        assertThat(accepted.getStatus()).isEqualTo(QueryJobStatus.PENDING);
        assertThat(accepted.getStatusUrl()).isEqualTo("/api/v1/queries/" + accepted.getJobId());

        QueryJob stored = queryJobRepository.findByJobId(accepted.getJobId()).orElseThrow();
        assertThat(stored.getUserEmail()).isEqualTo("alice@querypilot.test");
        assertThat(stored.getQuestion()).isEqualTo("count the customers");

        // Let the worker finish so cleanup does not race it.
        awaitStatus(accepted.getJobId(), QueryJobStatus.COMPLETED);
    }

    @Test
    void pending_to_running_to_completed() {
        when(queryService.executeQuery(any(), any())).thenReturn(QueryExecutionResponse.builder()
                .sql("SELECT count(*) FROM customers")
                .executionTimeMs(4)
                .rowCount(1)
                .columns(List.of("count"))
                .rows(List.of(Map.of("count", 42)))
                .build());

        UUID jobId = asUser("alice@querypilot.test",
                () -> queryJobService.submit("count the customers")).getJobId();

        awaitStatus(jobId, QueryJobStatus.COMPLETED);

        QueryJobResponse view = asUser("alice@querypilot.test",
                () -> queryJobService.getOwnedJob(jobId.toString()));
        assertThat(view.getStatus()).isEqualTo(QueryJobStatus.COMPLETED);
        assertThat(view.getStartedAt()).isNotNull();
        assertThat(view.getCompletedAt()).isNotNull();
        assertThat(view.getErrorMessage()).isNull();
        assertThat(view.getResult()).contains("\"rowCount\":1").contains("count");
    }

    @Test
    void pending_to_running_to_failed_with_a_safe_message() {
        when(queryService.executeQuery(any(), any()))
                .thenThrow(new LLMException("The AI model request failed. Please try again later."));

        UUID jobId = asUser("alice@querypilot.test",
                () -> queryJobService.submit("break the model")).getJobId();

        awaitStatus(jobId, QueryJobStatus.FAILED);

        QueryJobResponse view = asUser("alice@querypilot.test",
                () -> queryJobService.getOwnedJob(jobId.toString()));
        assertThat(view.getStatus()).isEqualTo(QueryJobStatus.FAILED);
        assertThat(view.getErrorMessage()).isEqualTo("The AI model request failed. Please try again later.");
        assertThat(view.getResult()).isNull();
    }

    @Test
    void an_unexpected_error_never_leaks_provider_details_into_the_job() {
        when(queryService.executeQuery(any(), any()))
                .thenThrow(new RuntimeException("Gemini rejected api_key=SEKRET-8f3d-should-not-surface"));

        UUID jobId = asUser("alice@querypilot.test",
                () -> queryJobService.submit("leak the key")).getJobId();

        awaitStatus(jobId, QueryJobStatus.FAILED);

        QueryJob stored = queryJobRepository.findByJobId(jobId).orElseThrow();
        assertThat(stored.getErrorMessage())
                .isEqualTo("The query could not be processed. Please try again.")
                .doesNotContain("SEKRET")
                .doesNotContain("api_key");
    }

    @Test
    void a_user_cannot_read_another_users_job() {
        UUID aliceJob = asUser("alice@querypilot.test",
                () -> queryJobService.submit("alice's question")).getJobId();

        assertThatThrownBy(() -> asUser("bob@querypilot.test",
                () -> queryJobService.getOwnedJob(aliceJob.toString())))
                .isInstanceOf(ResourceNotFoundException.class);

        QueryJobResponse ownerView = asUser("alice@querypilot.test",
                () -> queryJobService.getOwnedJob(aliceJob.toString()));
        assertThat(ownerView.getJobId()).isEqualTo(aliceJob);
    }

    @Test
    void a_malformed_or_unknown_job_id_is_not_found() {
        assertThatThrownBy(() -> asUser("alice@querypilot.test",
                () -> queryJobService.getOwnedJob("not-a-uuid")))
                .isInstanceOf(ResourceNotFoundException.class);

        assertThatThrownBy(() -> asUser("alice@querypilot.test",
                () -> queryJobService.getOwnedJob(UUID.randomUUID().toString())))
                .isInstanceOf(ResourceNotFoundException.class);
    }

    // --- helpers -------------------------------------------------------------

    private <T> T asUser(String email, java.util.function.Supplier<T> action) {
        SecurityContext context = SecurityContextHolder.createEmptyContext();
        context.setAuthentication(new UsernamePasswordAuthenticationToken(email, "n/a", List.of()));
        SecurityContextHolder.setContext(context);
        try {
            return action.get();
        } finally {
            SecurityContextHolder.clearContext();
        }
    }

    private void awaitStatus(UUID jobId, QueryJobStatus expected) {
        await(() -> queryJobRepository.findByJobId(jobId)
                .map(QueryJob::getStatus)
                .filter(expected::equals)
                .isPresent());
    }

    private void await(BooleanSupplier condition) {
        long deadline = System.nanoTime() + TIMEOUT.toNanos();
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) {
                return;
            }
            try {
                Thread.sleep(25);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(e);
            }
        }
        throw new AssertionError("condition not met within " + TIMEOUT);
    }
}
