# Phase 2 — event-driven NL2SQL

Phase 2 evolves QueryPilot **additively** toward an asynchronous architecture,
on the `feature/phase2-event-driven-nl2sql` branch. `main` remains the stable
**V1** baseline and is never modified.

> **Phase 3 / M0 update.** The Phase 2 path was stabilised on
> `feature/phase3-m0-stabilisation`: explicit job-owner propagation to workers,
> an atomic `PENDING → RUNNING` claim, duplicate deliveries of finished jobs
> acked and ignored, a separate Kafka switch
> (`querypilot.events.kafka.enabled`, defaulting to
> `querypilot.messaging.enabled`), Kafka `max.block.ms = 5000`, RabbitMQ
> prefetch 1 / concurrency 1–2, and Kafka behind a Compose profile. The
> sections below are updated where these change the behaviour; changes and
> verification evidence are in [`phase-3-m0.md`](phase-3-m0.md).

## Steps

| Step | Status | What it adds |
|---|---|---|
| **1 — Runtime boundary** | ✅ done | The `querypilot.messaging.enabled` flag (default `false`). No behaviour change. |
| **2 — In-process async query jobs** | ✅ done | `POST /api/v1/queries` + `GET /api/v1/queries/{id}`, a `QueryJob` entity + state machine, a bounded in-process executor. No broker. |
| **3 — RabbitMQ transport** | ✅ done | When `querypilot.messaging.enabled=true`, `POST /api/v1/queries` publishes a `QueryCommand` to the `query.process` queue; a consumer runs the **existing** `QueryService` pipeline, with manual ack, one retry, and a dead-letter queue. The in-process executor is not created in this mode. |
| **4 — Kafka lifecycle events** | ✅ done | When enabled, the query-job flow publishes `QUERY_REQUESTED` / `QUERY_STARTED` / `QUERY_COMPLETED` / `QUERY_FAILED` (JSON, keyed by `jobId`) to the single `query.events` topic. One consumer maintains a lightweight lifecycle projection. Kafka never runs SQL or drives job state. |
| **5 — SSE** | ⬜ not implemented | `GET /api/v1/queries/{id}/stream` — live status to the frontend. |

**RabbitMQ = command / work dispatch. Kafka = lifecycle / event stream.** They
are not interchangeable. **SSE does not exist** in the codebase.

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
| Infrastructure failure (state transition can't persist), first attempt | stays non-terminal (`RUNNING` once the job has been claimed) | `basicNack(requeue=true)` — one redelivery; it re-attempts the work only if the failure happened before the job was claimed (see below) |
| Infrastructure failure, redelivered | `FAILED` (best effort) | `basicNack(requeue=false)` → dead-lettered to `query.process.dlq` |
| Job already `RUNNING` (left by a crash or an earlier failed attempt, or **still being processed by another worker**) | claim refused — pipeline not run again; on the redelivered message the job is marked `FAILED`, even if another worker is still running it | as an infrastructure failure: requeued once, then `FAILED` + dead-lettered |
| Duplicate delivery of a `COMPLETED` / `FAILED` job (M0) | unchanged | **acked** and ignored — no events, no re-run |

No custom retry framework — a single redelivery driven by the AMQP
`redelivered` flag. **This redelivery is not a full retry.** Once a job has
been claimed (`RUNNING`), a redelivered message cannot claim it again, so a
failure after the claim (for example, the `COMPLETED` transition cannot be
persisted) always ends with the job `FAILED` and the message dead-lettered.
Only a failure before the claim is committed gets a second attempt.

**A running job can be marked `FAILED` even though its query succeeds.** If
RabbitMQ redelivers the message while the first worker is still running the
pipeline (for example, after that worker's channel or connection dropped), the
redelivered message finds the job `RUNNING`, marks it `FAILED` and is
dead-lettered. When the first worker then finishes, its `COMPLETED`
transition is refused because `FAILED` is terminal. The job stays `FAILED`,
although the query ran successfully once and a `SUCCESS` query-history entry
was saved for it. Observed in the M0 review with H2 and a mocked AMQP channel;
not yet reproduced against a real broker. This is the Phase 2 behaviour,
unchanged by M0.

Since M0 the `PENDING → RUNNING` transition is one conditional database
`UPDATE` (`QueryJobRepository.claimPending`), so of any number of concurrent
deliveries only one runs the pipeline. The consumer uses `prefetch = 1` and
1–2 concurrent consumers, and clears the `SecurityContext` after each message;
the job owner reaches `QueryService` explicitly from the persisted `QueryJob`.

## Kafka lifecycle events (Step 4)

Kafka carries **what happened**, not **what to do**. It is purely observational
in this phase.

### Topology

| | |
|---|---|
| topic | `query.events` — one topic, 1 partition, 1 replica (local KRaft broker) |
| message | JSON `QueryEvent` — `eventType`, `jobId`, `timestamp`, plus `rowCount` (COMPLETED) or `errorMessage` (FAILED, safe text only) |
| key | `jobId` — all lifecycle events for one query stay ordered within a partition |
| producer | `KafkaTemplate<String,String>`; failures are logged and swallowed; a send blocks at most `max.block.ms = 5000` ms when Kafka is unavailable (M0) |
| consumer | one `@KafkaListener` — `QueryLifecycleListener`, group `querypilot-lifecycle` |

`KafkaAutoConfiguration` is excluded by default and `@Import`ed only by
`QueryEventsKafkaConfig`, which is active only when Kafka events are enabled
(`KafkaEventsCondition`: `querypilot.events.kafka.enabled`, or, when unset,
`querypilot.messaging.enabled`), so **baseline mode has no `KafkaTemplate`, no
producer/consumer factory, and no connection attempt** (verified by
`MessagingDisabledContextTest`). Since M0, RabbitMQ can also run with Kafka
events off (`KafkaEventsSwitchWiringTest`).

### Event types & who emits them

| Event | Emitted from | When |
|---|---|---|
| `QUERY_REQUESTED` | `QueryJobServiceImpl.submit` | after the `QueryJob` is persisted, before dispatch |
| `QUERY_STARTED` | `QueryJobProcessor.process` | after the `RUNNING` transition commits |
| `QUERY_COMPLETED` | `QueryJobProcessor` | after the `COMPLETED` transition commits (carries `rowCount`) |
| `QUERY_FAILED` | `QueryJobProcessor` (all failure paths) | after the `FAILED` transition commits (carries the safe message) |

When Kafka events are disabled, `QueryEventEmitter` resolves to `NoOpQueryEventEmitter`
— the same processing code runs, no events are produced.

### Producer flow

```
POST /api/v1/queries → save QueryJob PENDING → emit QUERY_REQUESTED → RabbitMQ dispatch
RabbitMQ consumer → QueryJobProcessor.process:
    markRunning  → emit QUERY_STARTED
    QueryService.executeQuery(...)          ← unchanged NL2SQL pipeline
    markCompleted → emit QUERY_COMPLETED     |   markFailed → emit QUERY_FAILED
```

A Kafka publish failure is logged only — it never changes the `QueryJob`
outcome, never rolls back the transaction, never reaches the API response.

### Consumer flow

```
query.events → QueryLifecycleListener.onEvent(json):
    parse QueryEvent  (unparseable → log + skip)
    latestByJob.put(jobId, event)     ← bounded in-memory LRU (max 1000 jobs)
    log "Query lifecycle: <type> job=<id> at <ts>"
```

The consumer **never** runs SQL, calls the LLM, bypasses `QueryService`, or
writes `QueryJob` state — that stays entirely with the RabbitMQ worker.

### RabbitMQ vs Kafka responsibility

| | RabbitMQ (`query.process`) | Kafka (`query.events`) |
|---|---|---|
| role | command / work dispatch | lifecycle / event stream |
| semantics | one consumer does the work, acks it | broadcast; consumers observe |
| payload | `QueryCommand { jobId, question }` | `QueryEvent` metadata |
| on failure | retry once → dead-letter queue | publish failure logged, swallowed |
| drives job state? | yes (via `QueryJobProcessor`) | never |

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
4. `querypilot.messaging.enabled=false` (with the Kafka switch unset) remains
   the baseline configuration and requires no broker; RabbitMQ components are
   gated with `@ConditionalOnProperty`, Kafka components with
   `KafkaEventsCondition`, each with a conditional autoconfig import.

## Configuration

| Property / env | Default | Meaning |
|---|---|---|
| `querypilot.messaging.enabled` / `QUERYPILOT_MESSAGING_ENABLED` | `false` | `true` routes `POST /api/v1/queries` through RabbitMQ (and, by default, turns on Kafka lifecycle events). Requires running RabbitMQ. |
| `querypilot.events.kafka.enabled` / `QUERYPILOT_EVENTS_KAFKA_ENABLED` (M0) | follows `querypilot.messaging.enabled` | Kafka lifecycle events on / off, independently of RabbitMQ. Requires running Kafka when on. |
| `spring.rabbitmq.host` / `.port` / `.username` / `.password` | `localhost` / `5672` / `guest` / `guest` | RabbitMQ connection (only when enabled). |
| `spring.rabbitmq.listener.simple.prefetch` / `.concurrency` / `.max-concurrency` (M0) | `1` / `1` / `2` | Query-job consumer limits. |
| `spring.kafka.bootstrap-servers` / `SPRING_KAFKA_BOOTSTRAP_SERVERS` | `localhost:9092` | Kafka connection (only when Kafka events are enabled). |
| `spring.kafka.producer.properties.max.block.ms` / `SPRING_KAFKA_PRODUCER_MAX_BLOCK_MS` (M0) | `5000` | Longest an event send may block when Kafka is unavailable. |
| `spring.kafka.consumer.group-id` / `SPRING_KAFKA_CONSUMER_GROUP_ID` | `querypilot-lifecycle` | Lifecycle consumer group. |

## Local infrastructure

`docker/docker-compose.yml`:

| Service | Port | Needed for |
|---|---|---|
| `postgres` | 5432 | always (V1 and Phase 2) |
| `rabbitmq` (management UI) | 5672 / 15672 | `querypilot.messaging.enabled=true` |
| `kafka` (KRaft, single node, **no ZooKeeper**) — profile `kafka` | 9092 | Kafka events enabled |
| `kafka-ui` — profile `kafka` | 8085 | optional — watch `query.events` during a demo |

`docker compose up -d` starts `postgres` + `rabbitmq`; `--profile kafka` adds
`kafka` + `kafka-ui` (M0).

All local, open-source, zero-cost.

### Not solved yet (deferred)

- Durable job recovery on the broker side beyond one RabbitMQ redelivery + DLQ.
  A job stuck `RUNNING` after a crash is not re-driven (on redelivery it is
  marked `FAILED`; in-process jobs are not recovered after a restart — a
  recovery sweeper is planned for Phase 3 / M6).
- Result-size limits — a completed job stores its full result as JSON.
- Transactional outbox / publisher confirms — a RabbitMQ publish that fails
  after the job is persisted marks the job `FAILED`; a publish silently lost by
  the broker (no publisher confirms) leaves the job `PENDING`; a Kafka publish
  failure is logged and the event is simply lost. Kafka event delivery is
  best-effort.
- Event ordering across producers — `QUERY_REQUESTED` (API thread) and
  `QUERY_STARTED` (consumer thread) share the `jobId` key but are emitted from
  different threads, so a rare out-of-order append is possible; timestamps in
  the events disambiguate.
