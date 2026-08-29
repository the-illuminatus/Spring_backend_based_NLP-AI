/**
 * Phase 2, Step 2 — in-process asynchronous NL2SQL query jobs.
 * <p>
 * A {@code POST /api/v1/queries} request persists a {@link com.querypilot.query.job.QueryJob}
 * and hands it to a dedicated bounded executor; the worker runs the existing
 * synchronous {@code QueryService} pipeline and records the outcome on the job,
 * which the client polls via {@code GET /api/v1/queries/{id}}.
 * <p>
 * No message broker is involved. This is deliberately an intermediate
 * architecture: a later step replaces the in-process executor with RabbitMQ
 * without duplicating the NL2SQL core. The V1 synchronous endpoint
 * {@code POST /api/v1/query/generate} is unaffected.
 */
package com.querypilot.query.job;
