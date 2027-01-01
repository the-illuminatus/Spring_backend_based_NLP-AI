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
| queue `query.process.recheck` (JOB-1) | delay queue for deliveries of a job that another worker holds. Per-message TTL; expired messages dead-letter back to `query.process`. No consumer. |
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
| Infrastructure failure before the job is claimed, first attempt | stays `PENDING` | `basicNack(requeue=true)` — one redelivery, which re-attempts the work |
| Infrastructure failure while claiming, redelivered, job still `PENDING` | `FAILED` (best effort) | `basicNack(requeue=false)` → dead-lettered to `query.process.dlq` |
| Infrastructure failure while claiming, redelivered, job already `RUNNING` (E1) | unchanged: the job can **stay `RUNNING`** (see *Not solved yet*) | `basicNack(requeue=false)` → dead-lettered to `query.process.dlq` |
| Infrastructure failure after this worker claimed the job (e.g. `COMPLETED` can't persist) | `FAILED`, set by the worker holding the claim | dead-lettered at once — a claimed job is never run again |
| The same, but the database is also unavailable for setting `FAILED` (E1) | stays `RUNNING` for now | requeued once; a message that was already redelivered is dead-lettered. If the redelivery can read the database, the recheck below applies |
| Job `RUNNING` under **another** worker's claim (JOB-1) | unchanged | parked in `query.process.recheck`, then **acked**; looked at again after `recheck-delay-ms` |
| Job still `RUNNING` after `max-rechecks` (worker presumed crashed) | `FAILED` | dead-lettered |
| Job `RUNNING` under another worker's claim, but the message cannot be parked (for example, the recheck queue is missing) | unchanged: a live worker still finishes the job; if the worker is dead, the job **stays `RUNNING`** (see *Not solved yet*) | requeued once, then dead-lettered |
| Duplicate delivery of a `COMPLETED` / `FAILED` job (M0) | unchanged | **acked** and ignored — no events, no re-run |

No custom retry framework — a single redelivery driven by the AMQP
`redelivered` flag, and only for failures before the claim.

**Duplicate delivery while the job is running (JOB-1).** Only the worker whose
claim succeeded may finish a job. A second delivery that finds the job
`RUNNING` cannot know whether that worker is alive or crashed, so it neither
fails the job nor drops the message: it parks the message and checks again
later. Normally the job has finished by then and the message is acked. A job
that is still `RUNNING` after the whole period (default 40 × 15 s = 10 min,
`querypilot.messaging.recheck-delay-ms` / `max-rechecks`) is marked `FAILED`
and dead-lettered. All terminal transitions run under a row lock and never
overwrite a terminal state. Consequences:

- A job orphaned by a crash is reported `FAILED` only after about 10 minutes.
- The period must be longer than the longest legitimate job. A worker that is
  slower than that loses its result: the job stays `FAILED`.
- Before JOB-1 the second delivery marked the running job `FAILED` and the
  first worker's result was lost. Application versions without this fix still
  do that, so they must not consume `query.process` at the same time as versions
  with it. Stop all old instances before starting new ones, and do the same in
  reverse for a rollback. This is an operational restriction from reading the
  code, not a tested procedure (E2 in [`phase-3-m2.md`](phase-3-m2.md#risks-recorded-after-the-merge)).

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
| key | `jobId` — all lifecycle events for one query go to the same partition; this does not guarantee their lifecycle order (see *Not solved yet*) |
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
  A job stuck `RUNNING` after a crash is not re-driven (it is marked `FAILED`
  once the recheck period is over; in-process jobs are not recovered after a restart — a
  recovery sweeper is planned for Phase 3 / M6).
- Stale `RUNNING` jobs — if a worker dies **and** `query.process.recheck` is
  unavailable, the message is dead-lettered but nothing marks the job `FAILED`,
  so it can stay `RUNNING` indefinitely. This is an operational recovery
  limitation: an operator has to find and resolve such a job. A future stale-job
  recovery mechanism may address it.
- Stale `RUNNING` jobs after a database outage (E1) — if the database is
  unavailable while a job is claimed or its result is saved, the job state
  cannot be updated. A redelivered message can then be dead-lettered while the
  job stays `RUNNING`, even if the original worker is still alive:
  `failQuietly` deliberately leaves `RUNNING` jobs unchanged. Found by reading
  the code, not tested. Details are in
  [`phase-3-m2.md`](phase-3-m2.md#risks-recorded-after-the-merge).
- Result-size limits — a completed job stores its full result as JSON.
- Transactional outbox / publisher confirms — a RabbitMQ publish that fails
  after the job is persisted marks the job `FAILED`; a publish silently lost by
  the broker (no publisher confirms) leaves the job `PENDING`; a Kafka publish
  failure is logged and the event is simply lost. Kafka event delivery is
  best-effort.
- Event ordering across producers — `QUERY_REQUESTED` (API thread) and
  `QUERY_STARTED` / `QUERY_COMPLETED` (consumer thread) share the `jobId` key,
  but they can come from different application instances. Kafka preserves
  record order within a partition, but independent producers do not have a
  coordinated global ordering guarantee. Events from different application
  instances can therefore arrive at the broker in an order different from their
  logical lifecycle order: `QUERY_REQUESTED` can be stored after later events.
  This was observed in 5 of 175 jobs (see `phase-3-m2.md`). Consumers must not
  assume a global event order. Sorting by timestamp and checking state
  transitions can reduce the problem but do not guarantee the order.
