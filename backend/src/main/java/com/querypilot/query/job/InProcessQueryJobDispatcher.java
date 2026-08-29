package com.querypilot.query.job;

import com.querypilot.constant.ApplicationConstants;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.task.AsyncTaskExecutor;
import org.springframework.core.task.TaskRejectedException;
import org.springframework.stereotype.Component;

import java.util.UUID;

/**
 * Default (baseline) dispatcher: runs the job on the bounded in-process
 * {@code queryJobExecutor}. No message broker.
 *
 * <p>Active only when {@code querypilot.messaging.enabled} is {@code false} or
 * absent — when RabbitMQ is enabled this bean is not created, so there is never
 * more than one active execution path.
 */
@Component
@ConditionalOnProperty(prefix = "querypilot.messaging", name = "enabled", havingValue = "false", matchIfMissing = true)
public class InProcessQueryJobDispatcher implements QueryJobDispatcher {

    private static final Logger log = LoggerFactory.getLogger(InProcessQueryJobDispatcher.class);

    private final QueryJobProcessor processor;
    private final AsyncTaskExecutor executor;

    public InProcessQueryJobDispatcher(QueryJobProcessor processor,
                                       @Qualifier(QueryJobAsyncConfig.EXECUTOR_BEAN) AsyncTaskExecutor executor) {
        this.processor = processor;
        this.executor = executor;
    }

    @Override
    public void dispatch(UUID jobId, String question) {
        try {
            executor.execute(() -> runSafely(jobId, question));
        } catch (TaskRejectedException ex) {
            log.warn("Query job {} rejected by the executor (busy); marking FAILED", jobId, ex);
            processor.failQuietly(jobId, ApplicationConstants.QUERY_JOB_BUSY_MESSAGE);
        }
    }

    private void runSafely(UUID jobId, String question) {
        try {
            processor.process(jobId, question);
        } catch (RuntimeException ex) {
            log.error("In-process query job {} could not be processed", jobId, ex);
            processor.failQuietly(jobId, ApplicationConstants.QUERY_JOB_PROCESSING_FAILED_MESSAGE);
        }
    }
}
