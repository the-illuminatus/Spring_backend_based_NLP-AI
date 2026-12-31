package com.querypilot.query.job;

import java.util.UUID;

/**
 * This worker claimed the job but an infrastructure failure stopped it from
 * finishing; the job has been marked {@code FAILED}. A claimed job is never run
 * again, so a retry is pointless and the message should be dead-lettered.
 */
public class ClaimedJobFailedException extends RuntimeException {

    public ClaimedJobFailedException(UUID jobId, Throwable cause) {
        super("Claimed query job could not be finished and was marked FAILED: " + jobId, cause);
    }
}
