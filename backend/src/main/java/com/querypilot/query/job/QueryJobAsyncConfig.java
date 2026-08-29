package com.querypilot.query.job;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.task.AsyncTaskExecutor;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.security.task.DelegatingSecurityContextAsyncTaskExecutor;

import java.util.concurrent.ThreadPoolExecutor;

/**
 * Bounded executor for the in-process query-job transport
 * ({@link InProcessQueryJobDispatcher}). Only created in baseline mode — when
 * {@code querypilot.messaging.enabled=true} the RabbitMQ consumer's listener
 * container provides the worker threads instead, and this pool is not created.
 *
 * <p>Wrapped in {@link DelegatingSecurityContextAsyncTaskExecutor} so the
 * submitting user's {@code SecurityContext} reaches the worker thread — the
 * existing {@code QueryService} pipeline records query history against the
 * authenticated user.
 */
@Configuration
@ConditionalOnProperty(prefix = "querypilot.messaging", name = "enabled", havingValue = "false", matchIfMissing = true)
public class QueryJobAsyncConfig {

    public static final String EXECUTOR_BEAN = "queryJobExecutor";

    @Bean(EXECUTOR_BEAN)
    public AsyncTaskExecutor queryJobExecutor() {
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(2);
        executor.setMaxPoolSize(4);
        executor.setQueueCapacity(50);
        executor.setThreadNamePrefix("query-job-");
        executor.setRejectedExecutionHandler(new ThreadPoolExecutor.AbortPolicy());
        executor.setWaitForTasksToCompleteOnShutdown(true);
        executor.setAwaitTerminationSeconds(20);
        executor.initialize();
        return new DelegatingSecurityContextAsyncTaskExecutor(executor);
    }
}
