package com.querypilot.query.job;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.querypilot.constant.ApplicationConstants;
import com.querypilot.dto.request.QueryRequest;
import com.querypilot.dto.response.QueryExecutionResponse;
import com.querypilot.exception.InvalidSqlException;
import com.querypilot.exception.LLMException;
import com.querypilot.exception.QueryExecutionException;
import com.querypilot.service.QueryService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.UUID;
import java.util.function.Consumer;

/**
 * Runs one {@link QueryJob}: {@code RUNNING} → existing {@link QueryService}
 * pipeline → {@code COMPLETED} / {@code FAILED}. Shared by both transports —
 * the in-process executor ({@link InProcessQueryJobDispatcher}) and the
 * RabbitMQ consumer ({@link QueryJobRabbitConsumer}).
 *
 * <p>Delegates all NL2SQL work, unchanged, to {@link QueryService} — it never
 * touches the LLM client, {@code SQLValidator}, or database client directly, so
 * the {@code LLM → SQLValidator → execution} boundary is preserved.
 *
 * <p>Each state transition runs in its own short transaction, so no database
 * transaction is held open across the LLM call. After each successful
 * transition a {@link QueryEvent} is emitted ({@code STARTED} / {@code COMPLETED}
 * / {@code FAILED}); event emission never blocks or fails processing.
 *
 * <p>Error handling:
 * <ul>
 *   <li>A <b>pipeline</b> failure ({@link InvalidSqlException},
 *       {@link LLMException}, {@link QueryExecutionException}, or any other
 *       runtime error from {@code executeQuery}) is terminal: the job is marked
 *       {@code FAILED} with a safe message and {@link #process} returns
 *       normally. Retrying would not help.</li>
 *   <li>An <b>infrastructure</b> failure (a state transition cannot be
 *       persisted) propagates out of {@link #process} so the caller can retry
 *       or dead-letter.</li>
 * </ul>
 */
@Component
public class QueryJobProcessor {

    private static final Logger log = LoggerFactory.getLogger(QueryJobProcessor.class);

    private final QueryJobRepository repository;
    private final QueryService queryService;
    private final ObjectMapper objectMapper;
    private final QueryEventEmitter eventEmitter;
    private final TransactionTemplate transactionTemplate;

    public QueryJobProcessor(QueryJobRepository repository,
                             QueryService queryService,
                             ObjectMapper objectMapper,
                             QueryEventEmitter eventEmitter,
                             PlatformTransactionManager transactionManager) {
        this.repository = repository;
        this.queryService = queryService;
        this.objectMapper = objectMapper;
        this.eventEmitter = eventEmitter;
        this.transactionTemplate = new TransactionTemplate(transactionManager);
    }

    public void process(UUID jobId, String question) {
        transition(jobId, QueryJob::markRunning);
        eventEmitter.emit(QueryEvent.started(jobId));

        QueryExecutionResponse result;
        try {
            result = queryService.executeQuery(QueryRequest.builder().question(question).build());
        } catch (InvalidSqlException | LLMException | QueryExecutionException ex) {
            // Curated, user-safe messages by contract (never raw provider/DB text).
            log.info("Query job {} failed: {}", jobId, ex.getMessage());
            fail(jobId, ex.getMessage());
            return;
        } catch (RuntimeException ex) {
            log.error("Query job {} failed unexpectedly in the pipeline", jobId, ex);
            fail(jobId, ApplicationConstants.QUERY_JOB_PROCESSING_FAILED_MESSAGE);
            return;
        }

        transition(jobId, job -> job.markCompleted(serialize(result)));
        eventEmitter.emit(QueryEvent.completed(jobId, result.getRowCount()));
        log.debug("Query job {} completed", jobId);
    }

    /** Best-effort {@code FAILED} transition; used when a job cannot be processed at all. */
    public void failQuietly(UUID jobId, String safeErrorMessage) {
        try {
            fail(jobId, safeErrorMessage);
        } catch (RuntimeException ex) {
            log.error("Query job {} could not be transitioned to FAILED", jobId, ex);
        }
    }

    private void fail(UUID jobId, String safeErrorMessage) {
        transition(jobId, job -> job.markFailed(safeErrorMessage));
        eventEmitter.emit(QueryEvent.failed(jobId, safeErrorMessage));
    }

    private void transition(UUID jobId, Consumer<QueryJob> mutation) {
        transactionTemplate.executeWithoutResult(status -> {
            QueryJob job = repository.findByJobId(jobId)
                    .orElseThrow(() -> new IllegalStateException("Query job not found: " + jobId));
            mutation.accept(job);
            // Managed within this transaction — dirty checking flushes on commit.
        });
    }

    private String serialize(QueryExecutionResponse result) {
        try {
            return objectMapper.writeValueAsString(result);
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("Failed to serialize query result", ex);
        }
    }
}
