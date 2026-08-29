package com.querypilot.query.job;

import com.querypilot.constant.ApiConstants;
import com.querypilot.constant.ApplicationConstants;
import com.querypilot.dto.response.QueryJobAcceptedResponse;
import com.querypilot.dto.response.QueryJobResponse;
import com.querypilot.exception.ResourceNotFoundException;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.UUID;

/**
 * Default {@link QueryJobService}.
 *
 * <p>{@link #submit(String)} is intentionally <b>not</b> {@code @Transactional}:
 * the {@code save} runs (and commits) in its own transaction before the job is
 * dispatched, so the worker — whether an in-process thread or a RabbitMQ
 * consumer — is guaranteed to see the row, and no transaction is held while the
 * request thread hands off.
 */
@Service
public class QueryJobServiceImpl implements QueryJobService {

    private final QueryJobRepository repository;
    private final QueryJobDispatcher dispatcher;
    private final QueryEventEmitter eventEmitter;

    public QueryJobServiceImpl(QueryJobRepository repository,
                               QueryJobDispatcher dispatcher,
                               QueryEventEmitter eventEmitter) {
        this.repository = repository;
        this.dispatcher = dispatcher;
        this.eventEmitter = eventEmitter;
    }

    @Override
    public QueryJobAcceptedResponse submit(String question) {
        QueryJob job = repository.save(QueryJob.builder()
                .jobId(UUID.randomUUID())
                .userEmail(currentUserEmail())
                .question(question)
                .status(QueryJobStatus.PENDING)
                .build());

        // Job accepted and persisted — emit the lifecycle event, then dispatch.
        eventEmitter.emit(QueryEvent.requested(job.getJobId()));
        dispatcher.dispatch(job.getJobId(), question);

        return QueryJobAcceptedResponse.of(job,
                ApiConstants.API_BASE_PATH + "/queries/" + job.getJobId());
    }

    @Override
    @Transactional(readOnly = true)
    public QueryJobResponse getOwnedJob(String rawJobId) {
        UUID jobId = parseJobId(rawJobId);
        QueryJob job = repository.findByJobId(jobId)
                .filter(owned -> owned.getUserEmail().equalsIgnoreCase(currentUserEmail()))
                .orElseThrow(() -> new ResourceNotFoundException(ApplicationConstants.QUERY_JOB_NOT_FOUND_MESSAGE));
        return QueryJobResponse.of(job);
    }

    private UUID parseJobId(String rawJobId) {
        try {
            return UUID.fromString(rawJobId);
        } catch (IllegalArgumentException ex) {
            // An unparsable id is reported identically to a missing one.
            throw new ResourceNotFoundException(ApplicationConstants.QUERY_JOB_NOT_FOUND_MESSAGE);
        }
    }

    private String currentUserEmail() {
        return SecurityContextHolder.getContext().getAuthentication().getName();
    }
}
