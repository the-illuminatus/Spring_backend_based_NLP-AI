/**
 * Phase 2 — asynchronous, event-driven NL2SQL query jobs.
 * <p>
 * A {@code POST /api/v1/queries} request persists a
 * {@link com.querypilot.query.job.QueryJob} and hands it to the active
 * {@link com.querypilot.query.job.QueryJobDispatcher}; the shared
 * {@link com.querypilot.query.job.QueryJobProcessor} then runs the existing
 * synchronous {@code QueryService} pipeline and records the outcome on the job,
 * which the client polls via {@code GET /api/v1/queries/{id}}.
 * <p>
 * The transport is selected by {@code querypilot.messaging.enabled}:
 * <ul>
 *   <li>{@code false} (default) — a bounded in-process executor
 *       ({@link com.querypilot.query.job.InProcessQueryJobDispatcher}); no
 *       message broker.</li>
 *   <li>{@code true} — RabbitMQ work dispatch
 *       ({@link com.querypilot.query.job.RabbitQueryJobDispatcher} →
 *       {@link com.querypilot.query.job.QueryJobRabbitConsumer}).</li>
 * </ul>
 * Kafka lifecycle events
 * ({@link com.querypilot.query.job.KafkaQueryEventEmitter} →
 * {@link com.querypilot.query.job.QueryLifecycleListener}) are switched by
 * {@code querypilot.events.kafka.enabled}, which defaults to
 * {@code querypilot.messaging.enabled} (Phase 3 / M0); when off, the
 * {@link com.querypilot.query.job.NoOpQueryEventEmitter} is active.
 * The NL2SQL core is reused, never duplicated. The V1 synchronous endpoint
 * {@code POST /api/v1/query/generate} is unaffected.
 */
package com.querypilot.query.job;
