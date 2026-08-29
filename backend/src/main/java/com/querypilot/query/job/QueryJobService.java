package com.querypilot.query.job;

import com.querypilot.dto.response.QueryJobAcceptedResponse;
import com.querypilot.dto.response.QueryJobResponse;

/**
 * Owns creation and retrieval of asynchronous {@link QueryJob}s.
 *
 * <p>{@link #submit(String)} persists a {@code PENDING} job and hands it to the
 * active {@link QueryJobDispatcher} (in-process executor by default, RabbitMQ
 * when {@code querypilot.messaging.enabled=true}); state transitions are then
 * driven by {@link QueryJobProcessor}. All read access is scoped to the
 * authenticated user.
 *
 * <p>This service never generates, validates, or executes SQL itself — the
 * processor invokes the existing {@link com.querypilot.service.QueryService}
 * pipeline for that, so the {@code LLM -> SQLValidator -> execution} boundary
 * is unchanged.
 */
public interface QueryJobService {

    /** Persist a new job for the current user and submit it for processing. */
    QueryJobAcceptedResponse submit(String question);

    /** Current state of a job the authenticated user owns. */
    QueryJobResponse getOwnedJob(String jobId);
}
