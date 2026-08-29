package com.querypilot.query.job;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.querypilot.constant.ApplicationConstants;
import com.querypilot.dto.response.QueryExecutionResponse;
import com.querypilot.exception.LLMException;
import com.querypilot.service.QueryService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.transaction.PlatformTransactionManager;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * Shared processing core: it runs the existing {@link QueryService} pipeline,
 * maps failures to safe messages, and lets infrastructure failures propagate so
 * the transport (in-process executor or RabbitMQ consumer) can retry / DLQ.
 */
@ExtendWith(MockitoExtension.class)
class QueryJobProcessorTest {

    @Mock
    private QueryJobRepository repository;

    @Mock
    private QueryService queryService;

    @Mock
    private PlatformTransactionManager transactionManager;

    private QueryJobProcessor processor;

    @BeforeEach
    void setUp() {
        processor = new QueryJobProcessor(repository, queryService, new ObjectMapper(), transactionManager);
    }

    private QueryJob pendingJob(UUID id) {
        return QueryJob.builder()
                .jobId(id).userEmail("user@querypilot.test").question("q").status(QueryJobStatus.PENDING)
                .build();
    }

    @Test
    void completes_the_job_via_the_existing_query_service() {
        UUID id = UUID.randomUUID();
        QueryJob job = pendingJob(id);
        when(repository.findByJobId(id)).thenReturn(Optional.of(job));
        when(queryService.executeQuery(any())).thenReturn(QueryExecutionResponse.builder()
                .sql("SELECT 1").executionTimeMs(2).rowCount(0).columns(List.of()).rows(List.of()).build());

        processor.process(id, "q");

        verify(queryService).executeQuery(any());
        assertThat(job.getStatus()).isEqualTo(QueryJobStatus.COMPLETED);
        assertThat(job.getStartedAt()).isNotNull();
        assertThat(job.getResultJson()).contains("\"sql\":\"SELECT 1\"");
    }

    @Test
    void a_pipeline_business_failure_marks_failed_with_the_safe_message_and_returns() {
        UUID id = UUID.randomUUID();
        QueryJob job = pendingJob(id);
        when(repository.findByJobId(id)).thenReturn(Optional.of(job));
        when(queryService.executeQuery(any()))
                .thenThrow(new LLMException(ApplicationConstants.LLM_REQUEST_FAILED_MESSAGE));

        processor.process(id, "q");

        assertThat(job.getStatus()).isEqualTo(QueryJobStatus.FAILED);
        assertThat(job.getErrorMessage()).isEqualTo(ApplicationConstants.LLM_REQUEST_FAILED_MESSAGE);
    }

    @Test
    void an_unexpected_pipeline_error_is_mapped_to_a_generic_message_and_never_leaks() {
        UUID id = UUID.randomUUID();
        QueryJob job = pendingJob(id);
        when(repository.findByJobId(id)).thenReturn(Optional.of(job));
        when(queryService.executeQuery(any()))
                .thenThrow(new RuntimeException("datasource url=jdbc://secret password=hunter2"));

        processor.process(id, "q");

        assertThat(job.getStatus()).isEqualTo(QueryJobStatus.FAILED);
        assertThat(job.getErrorMessage())
                .isEqualTo(ApplicationConstants.QUERY_JOB_PROCESSING_FAILED_MESSAGE)
                .doesNotContain("secret")
                .doesNotContain("hunter2");
    }

    @Test
    void an_infrastructure_failure_propagates_so_the_transport_can_retry_or_dlq() {
        UUID id = UUID.randomUUID();
        when(repository.findByJobId(id)).thenReturn(Optional.empty());

        assertThatThrownBy(() -> processor.process(id, "q")).isInstanceOf(IllegalStateException.class);
        verifyNoInteractions(queryService);
    }
}
