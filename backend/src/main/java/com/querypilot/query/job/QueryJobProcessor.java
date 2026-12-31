package com.querypilot.query.job;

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
import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

import java.time.LocalDateTime;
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
 *
 * <p>Result serialisation (M2 contract): the result is written with the application's Jackson 3
 * {@link JsonMapper} bean — the same instance Spring MVC uses to write synchronous V1 responses —
 * so equivalent synchronous and asynchronous rows have one representation. Previously stored
 * {@code result_json} text is never re-read or rewritten here.
 *
 * <p>Ownership (JOB-1): a job is claimed at most once in its lifetime, and only
 * the caller whose claim succeeded runs the pipeline and finalises the job. A
 * delivery that finds the job {@code RUNNING} under another worker's claim is
 * reported as {@link Outcome#HELD_BY_ANOTHER_WORKER} — it is not a failure and
 * never changes the job. Every terminal transition re-checks the current state
 * under a row lock, so a terminal state is never overwritten.
 */
@Component
public class QueryJobProcessor {

    private static final Logger log = LoggerFactory.getLogger(QueryJobProcessor.class);

    /** What {@link #process} did with a delivery. */
    public enum Outcome {
        /** The job is in a terminal state (reached now, or by an earlier delivery). */
        FINISHED,
        /** Another delivery claimed the job and has not finished it: still working, or crashed. */
        HELD_BY_ANOTHER_WORKER
    }

    private final QueryJobRepository repository;
    private final QueryService queryService;
    private final JsonMapper jsonMapper;
    private final QueryEventEmitter eventEmitter;
    private final TransactionTemplate transactionTemplate;

    public QueryJobProcessor(QueryJobRepository repository,
                             QueryService queryService,
                             JsonMapper jsonMapper,
                             QueryEventEmitter eventEmitter,
                             PlatformTransactionManager transactionManager) {
        this.repository = repository;
        this.queryService = queryService;
        this.jsonMapper = jsonMapper;
        this.eventEmitter = eventEmitter;
        this.transactionTemplate = new TransactionTemplate(transactionManager);
    }

    /**
     * Processes one delivery of a job.
     *
     * @throws ClaimedJobFailedException if this worker claimed the job but could
     *         not finish it; the job has already been marked {@code FAILED}
     * @throws RuntimeException on any other infrastructure failure
     */
    public Outcome process(UUID jobId, String question) {
        Claim claim = claim(jobId);
        if (!claim.acquired()) {
            return claim.outcome();
        }
        try {
            run(jobId, question, claim.owner());
            return Outcome.FINISHED;
        } catch (RuntimeException ex) {
            // Only the claim holder can tell this apart from a job that is still
            // being processed, so it must be finalised here: a redelivery would
            // just find the job RUNNING.
            boolean markedFailed;
            try {
                markedFailed = fail(jobId, ApplicationConstants.QUERY_JOB_PROCESSING_FAILED_MESSAGE);
            } catch (RuntimeException failure) {
                ex.addSuppressed(failure);
                throw ex;
            }
            if (markedFailed) {
                throw new ClaimedJobFailedException(jobId, ex);
            }
            log.warn("Query job {} was already finished when its worker failed", jobId, ex);
            return Outcome.FINISHED;
        }
    }

    private void run(UUID jobId, String question, String owner) {
        eventEmitter.emit(QueryEvent.started(jobId));

        QueryExecutionResponse result;
        try {
            // The owner comes from the persisted job, never from the worker
            // thread's security context (a RabbitMQ listener thread has none).
            result = queryService.executeQuery(QueryRequest.builder().question(question).build(), owner);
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

        String resultJson = serialize(result);
        if (finish(jobId, job -> job.markCompleted(resultJson))) {
            eventEmitter.emit(QueryEvent.completed(jobId, result.getRowCount()));
            log.debug("Query job {} completed", jobId);
        }
    }

    /**
     * Best-effort {@code FAILED} transition for a job that <b>nobody has
     * claimed</b> (it could not be dispatched, or could not be claimed). A
     * {@code RUNNING} job belongs to the worker that claimed it and is left alone.
     */
    public void failQuietly(UUID jobId, String safeErrorMessage) {
        try {
            boolean failed = Boolean.TRUE.equals(transactionTemplate.execute(status -> {
                QueryJob job = lock(jobId);
                if (job.getStatus() != QueryJobStatus.PENDING) {
                    log.warn("Query job {} is {}; not marking it FAILED", jobId, job.getStatus());
                    return false;
                }
                job.markFailed(safeErrorMessage);
                return true;
            }));
            if (failed) {
                eventEmitter.emit(QueryEvent.failed(jobId, safeErrorMessage));
            }
        } catch (RuntimeException ex) {
            log.error("Query job {} could not be transitioned to FAILED", jobId, ex);
        }
    }

    /**
     * Fails a job whose worker is presumed dead: it was still {@code RUNNING}
     * after the full recheck period.
     *
     * @return {@code true} if the job was marked {@code FAILED}; {@code false}
     *         if its worker had finished it after all
     */
    public boolean failAbandoned(UUID jobId, String safeErrorMessage) {
        return fail(jobId, safeErrorMessage);
    }

    private boolean fail(UUID jobId, String safeErrorMessage) {
        boolean failed = finish(jobId, job -> job.markFailed(safeErrorMessage));
        if (failed) {
            eventEmitter.emit(QueryEvent.failed(jobId, safeErrorMessage));
        }
        return failed;
    }

    /**
     * Claims the job ({@code PENDING → RUNNING}) atomically, in its own short
     * transaction.
     * <ul>
     *   <li>Claimed by this caller → the owner; the pipeline may run. Only one
     *       caller can ever get here for a given job (at-most-once execution).</li>
     *   <li>Job already {@code COMPLETED}/{@code FAILED} →
     *       {@link Outcome#FINISHED}: a duplicate delivery, ignored.</li>
     *   <li>Job {@code RUNNING} → {@link Outcome#HELD_BY_ANOTHER_WORKER}. The
     *       database cannot tell a live worker from a crashed one, so the
     *       caller decides how long to wait.</li>
     *   <li>Job missing → {@link IllegalStateException}.</li>
     * </ul>
     */
    private Claim claim(UUID jobId) {
        return transactionTemplate.execute(status -> {
            int claimed = repository.claimPending(jobId, LocalDateTime.now(),
                    QueryJobStatus.PENDING, QueryJobStatus.RUNNING);
            QueryJob job = repository.findByJobId(jobId)
                    .orElseThrow(() -> new IllegalStateException("Query job not found: " + jobId));
            if (claimed == 1) {
                return new Claim(job.getUserEmail(), null);
            }
            if (job.getStatus().isTerminal()) {
                log.info("Ignoring duplicate delivery of query job {} (already {})", jobId, job.getStatus());
                return new Claim(null, Outcome.FINISHED);
            }
            if (job.getStatus() == QueryJobStatus.RUNNING) {
                return new Claim(null, Outcome.HELD_BY_ANOTHER_WORKER);
            }
            throw new IllegalStateException(
                    "Illegal query job transition: " + job.getStatus() + " -> " + QueryJobStatus.RUNNING);
        });
    }

    /** Result of a claim attempt: the job owner if acquired, otherwise the outcome to report. */
    private record Claim(String owner, Outcome outcome) {
        boolean acquired() {
            return outcome == null;
        }
    }

    /**
     * Applies a terminal transition while holding the job's row lock, so the
     * state check and the write are one atomic step across all instances.
     *
     * @return {@code false}, changing nothing, if the job is already terminal
     */
    private boolean finish(UUID jobId, Consumer<QueryJob> mutation) {
        return Boolean.TRUE.equals(transactionTemplate.execute(status -> {
            QueryJob job = lock(jobId);
            if (job.getStatus().isTerminal()) {
                log.warn("Query job {} is already {}; keeping that state", jobId, job.getStatus());
                return false;
            }
            mutation.accept(job);
            // Managed within this transaction — dirty checking flushes on commit.
            return true;
        }));
    }

    private QueryJob lock(UUID jobId) {
        return repository.findByJobIdForUpdate(jobId)
                .orElseThrow(() -> new IllegalStateException("Query job not found: " + jobId));
    }

    private String serialize(QueryExecutionResponse result) {
        try {
            return jsonMapper.writeValueAsString(result);
        } catch (JacksonException ex) {
            throw new IllegalStateException("Failed to serialize query result", ex);
        }
    }
}
