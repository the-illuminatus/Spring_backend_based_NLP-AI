# Phase 2 — event-driven NL2SQL

Phase 2 evolves QueryPilot **additively** toward an asynchronous architecture,
on the `feature/phase2-event-driven-nl2sql` branch. `main` remains the stable
**V1** baseline and is never modified.

## Steps

| Step | Status | What it adds |
|---|---|---|
| **1 — Runtime boundary** | ✅ done | The `querypilot.messaging.enabled` flag (default `false`). No behaviour change. |
| **2 — In-process async query jobs** | ✅ done | `POST /api/v1/queries` + `GET /api/v1/queries/{id}`, a `QueryJob` entity + state machine, a bounded in-process executor. No broker. |
| **3 — RabbitMQ transport** | ✅ done | When `querypilot.messaging.enabled=true`, `POST /api/v1/queries` publishes a `QueryCommand` to the `query.process` queue; a consumer runs the **existing** `QueryService` pipeline, with manual ack, one retry, and a dead-letter queue. The in-process executor is not created in this mode. |
| **4 — Kafka** | ⬜ not implemented | Query-lifecycle event stream, independent consumers. |
| **5 — SSE** | ⬜ not implemented | `GET /api/v1/queries/{id}/stream` — live status to the frontend. |

**Kafka does not exist in the codebase** — no `spring-kafka`, no Kafka container,
no Kafka UI. SSE does not exist.

## The V1 synchronous path is unchanged

```
POST /api/v1/query/generate
  → QueryController → QueryService.executeQuery(...)
  → PromptService → LLMClient (Gemini) → SQLValidator → QueryExecutionService → PostgreSQL → QueryHistoryService
  → 200 with ApiResponse<QueryExecutionResponse>
```

Still synchronous, same route, same contract, same code path. Not routed through
`QueryJob`, not affected by `querypilot.messaging.enabled`. The Angular frontend's
flow is untouched.

## The async query job API (Steps 2–3)

```
POST /api/v1/queries  { "question": "..." }        (JWT required)
  → validate question (@NotBlank, as the V1 API does)
  → QueryJobService.submit: persist QueryJob (PENDING, owner = authenticated user), COMMIT
  → QueryJobDispatcher.dispatch(jobId, question)
  → 202 Accepted  { jobId, status: PENDING, createdAt, statusUrl }      ← no SQL, no result

GET /api/v1/queries/{id}   (JWT required, owner-scoped; 404 for unknown / not owned / malformed id)
  → PENDING | RUNNING          → timestamps only
  → COMPLETED                  → result (same shape as the V1 QueryExecutionResponse)
  → FAILED                     → errorMessage (safe, user-facing; never a raw provider/DB error)
```

### Transport is selected by `querypilot.messaging.enabled`

Exactly one `QueryJobDispatcher` bean is active. Both call the **same**
`QueryJobProcessor`, which runs the unchanged `QueryService` pipeline.

```
enabled = false (default)                     enabled = true
────────────────────────────────              ─────────────────────────────────────────────
InProcessQueryJobDispatcher                   RabbitQueryJobDispatcher
  → queryJobExecutor (2–4 threads,              → rabbitTemplate.convertAndSend("query.process",
     bounded queue 50)                             QueryCommand{jobId, question}, correlationId=jobId)
  → QueryJobProcessor.process                          │
                                                       ▼  RabbitMQ  query.process
                                              QueryJobRabbitConsumer  (@RabbitListener, MANUAL ack)
                                                → QueryJobProcessor.process
                                                → basicAck  (only after terminal state persisted)
```

`QueryJobProcessor.process`:

```
markRunning (own short tx)
  → QueryService.executeQuery(question)   ← existing pipeline: PromptService → LLM → SQLValidator
                                             → QueryExecutionService → PostgreSQL → QueryHistoryService
  → markCompleted(resultJson)  |  markFailed(safeMessage)   (own short tx)
```

No DB transaction is held across the LLM call.

### RabbitMQ topology (minimal — no custom exchange)

| Object | Purpose |
|---|---|
| queue `query.process` | work queue. Args: `x-dead-letter-exchange=""`, `x-dead-letter-routing-key="query.process.dlq"`. |
| queue `query.process.dlq` | dead letters, for inspection. No consumer. |
| publish | default exchange, routing key `query.process`. |

Declared by `RabbitAdmin` on connection. `RabbitAutoConfiguration` is excluded
by default and `@Import`ed only by `QueryJobMessagingConfig`
(`@ConditionalOnProperty ... enabled=true`), so **baseline mode has no
connection factory and makes no connection attempt** (verified by
`MessagingDisabledContextTest`).

### Failure handling (RabbitMQ)

| Situation | Job outcome | Message |
|---|---|---|
| Pipeline business failure (bad SQL, LLM error, execution error) | `FAILED` with a safe, curated message | **acked** (state persisted; retrying would not help) |
| Unexpected pipeline error | `FAILED` with a generic message (no leak) | **acked** |
| Infrastructure failure (state transition can't persist), first attempt | stays non-terminal | `basicNack(requeue=true)` — one retry |
| Infrastructure failure, redelivered | `FAILED` (best effort) | `basicNack(requeue=false)` → dead-lettered to `query.process.dlq` |

No custom retry framework — a single redelivery driven by the AMQP
`redelivered` flag.

### State machine

```
PENDING ──▶ RUNNING ──▶ COMPLETED
   │           │
   └────▶ FAILED ◀───────┘
```

Enforced by the `QueryJob` entity itself (`markRunning` / `markCompleted` /
`markFailed`, each checking `QueryJobStatus.canTransitionTo`). No `setStatus` —
a job cannot move backwards. `PENDING → FAILED` covers "never dispatched".

## Invariants (all steps)

1. **`main` is the stable V1 baseline** and is never modified by Phase 2.
2. **Every generated SQL statement passes through `SQLValidator` before
   execution.** No path is `LLM → PostgreSQL`. Neither dispatcher nor the
   consumer touches the LLM client, validator, or database client directly —
   they call `QueryJobProcessor` → `QueryService` only.
3. Phase 2 is **additive**. The V1 synchronous endpoint keeps working, with the
   same contract, after every step.
4. `querypilot.messaging.enabled=false` remains the baseline configuration and
   requires no broker; broker components are gated behind it with
   `@ConditionalOnProperty` and a conditional autoconfig import.

## Configuration

| Property / env | Default | Meaning |
|---|---|---|
| `querypilot.messaging.enabled` / `QUERYPILOT_MESSAGING_ENABLED` | `false` | `true` routes `POST /api/v1/queries` through RabbitMQ. Requires a running broker. |
| `spring.rabbitmq.host` / `.port` / `.username` / `.password` | `localhost` / `5672` / `guest` / `guest` | Broker connection (only used when enabled). |

## Local infrastructure

`docker/docker-compose.yml` — PostgreSQL (always) + RabbitMQ with the
management UI on `http://localhost:15672` (only needed when messaging is
enabled). All local, open-source, zero-cost. No Kafka.

### Not solved yet (deferred)

- Durable job recovery on the broker side beyond one redelivery + DLQ. A job
  stuck `RUNNING` after a crash is not re-driven; the DLQ has no automatic
  reprocessing.
- Result-size limits — a completed job stores its full result as JSON.
- Publisher confirms / transactional outbox — a publish that fails after the job
  is persisted marks the job `FAILED` rather than guaranteeing delivery.
