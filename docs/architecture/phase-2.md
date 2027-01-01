# Phase 2 — event-driven NL2SQL

Phase 2 extends QueryPilot **additively** with an asynchronous, event-driven
path next to the synchronous **V1** path. V1 stays the default way to run a
query, and its endpoint and contract are unchanged. Phase 2 was developed on the
`feature/phase2-event-driven-nl2sql` branch.

"V1" and "V2" name the synchronous and asynchronous paths. They are not URL
versions: both are served under `/api/v1`.

> **Changed by Phase 3 M0.** This document describes the Phase 2 design. M0 later
> stabilised it, and this version contains M0. Places where M0 changed the
> behaviour are marked **M0**:
>
> - the worker passes the job's owner explicitly, which fixes the
>   [history-owner defect](#history-owner-defect-fixed-in-m0)
> - a job is claimed with one atomic database update
> - duplicates of finished jobs are acknowledged and ignored
> - Kafka events have their own switch, and a send blocks for at most 5 seconds
> - RabbitMQ consumers take one message at a time
> - Kafka runs behind a Compose profile
>
> M0 is implemented but not fully accepted. Its changes, test evidence and open
> checks are in [`phase-3-m0.md`](phase-3-m0.md). Later improvements from M2 are
> not part of this version.

## Steps

| Step | Status | What it adds |
|---|---|---|
| **1 — Runtime boundary** | ✅ done | The `querypilot.messaging.enabled` flag (default `false`). No behaviour change. |
| **2 — In-process async query jobs** | ✅ done | `POST /api/v1/queries` + `GET /api/v1/queries/{id}`, a `QueryJob` entity + state machine, a bounded in-process executor. No broker. |
| **3 — RabbitMQ transport** | ✅ done | When `querypilot.messaging.enabled=true`, `POST /api/v1/queries` publishes a `QueryCommand` to the `query.process` queue; a consumer runs the **existing** `QueryService` pipeline, with manual ack, one redelivery, and a dead-letter queue. The in-process executor is not created in this mode. |
| **4 — Kafka lifecycle events** | ✅ done | When enabled, the query-job flow publishes `QUERY_REQUESTED` / `QUERY_STARTED` / `QUERY_COMPLETED` / `QUERY_FAILED` (JSON, keyed by `jobId`) to the single `query.events` topic. One consumer maintains a lightweight lifecycle projection. Kafka never runs SQL or drives job state. **M0:** Kafka events have a separate switch. |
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
`QueryJob`, not affected by `querypilot.messaging.enabled`. The Angular frontend
uses this path only; it does not call the job API yet.

## The async query job API (Steps 2–3)

```
POST /api/v1/queries  { "question": "..." }        (JWT required)
  → validate question (@NotBlank, as the V1 API does)
  → QueryJobService.submit: persist QueryJob (PENDING, owner = authenticated user), COMMIT
  → QueryJobDispatcher.dispatch(jobId, question)
  → 202 Accepted  { jobId, status: PENDING, createdAt, statusUrl }      ← no SQL, no result

GET /api/v1/queries/{id}   (JWT required, owner-scoped; 404 for unknown / not owned / malformed id)
  → PENDING | RUNNING          → question and timestamps only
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
claim: PENDING → RUNNING (own short tx)   ← M0: one conditional UPDATE; Phase 2 used markRunning
  → QueryService.executeQuery(question, owner)   ← M0: owner read from the stored job
                                          ← existing pipeline: PromptService → LLM → SQLValidator
                                             → QueryExecutionService → PostgreSQL → QueryHistoryService
  → markCompleted(resultJson)  |  markFailed(safeMessage)   (own short tx)
```

`QueryHistoryService` saves a history entry for each successful query, so
asynchronous jobs appear in the user's history just like V1 requests. In Phase 2
this step failed in RabbitMQ mode, because of the
[history-owner defect](#history-owner-defect-fixed-in-m0) that M0 fixes.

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
| Infrastructure failure (state transition can't persist), first attempt | stays `PENDING`, or `RUNNING` if it had already started | `basicNack(requeue=true)` — one redelivery |
| Infrastructure failure, redelivered | `FAILED` (best effort) | `basicNack(requeue=false)` → dead-lettered to `query.process.dlq` |
| Redelivery of a job that is already `RUNNING` (after a crash, a dropped connection or a failed attempt) | start refused; `FAILED`, even if the first worker is still running it | dead-lettered |
| Duplicate delivery of a `COMPLETED` / `FAILED` job | unchanged | **M0:** acked and ignored, with no events and no second run. Phase 2: requeued once, then dead-lettered |

No custom retry framework — a single redelivery driven by the AMQP
`redelivered` flag. **This redelivery is not always a second attempt.** Once the
job is `RUNNING`, it cannot be started again, so only a failure before that
transition is committed is really retried.

**M0: atomic claim.** The Phase 2 start check read the job and then updated it, so
two messages for the same job that were processed at the same moment could both
pass it. M0 replaces this with one conditional database update
(`QueryJobRepository.claimPending`), so only one worker can start a job.

**M0: consumer limits.** Each consumer takes one unacknowledged message at a time
(`prefetch = 1`), and one or two consumers run per application instance. The
consumer also clears the `SecurityContext` after each message.

#### Remaining limitation: redelivery while the job is running (JOB-1)

This Phase 2 behaviour is unchanged in M0:

1. RabbitMQ redelivers a message while the first worker is still running the
   query, for example because that worker's connection dropped.
2. The redelivered message finds the job `RUNNING`, marks it `FAILED` and is
   dead-lettered.
3. When the first worker finishes, its `COMPLETED` transition is refused,
   because `FAILED` is final.

The job stays `FAILED`, although the query ran and a `SUCCESS` history entry was
saved. This was reproduced first with H2 and a mocked RabbitMQ channel, and on
2026-12-26 with a real RabbitMQ broker, running the M0 code with two active
consumers.

The atomic claim does not prevent this: it stops a second run, not the second
message from marking the job `FAILED`. A fix was developed separately in M2 (tag
[`phase3-m2`](https://github.com/the-illuminatus/Spring_backend_based_NLP-AI/tree/phase3-m2))
and is not part of this version.

### History-owner defect (fixed in M0)

| | |
|---|---|
| **Affected** | Phase 2 before M0: asynchronous jobs with `querypilot.messaging.enabled=true` |
| **Not affected** | V1 requests, and in-process jobs |
| **Status** | Fixed in Phase 3 M0, with automated test evidence. Not yet verified with a real RabbitMQ broker |

**Cause.** `QueryServiceImpl` saves the query history after the SQL has run. In
Phase 2, `QueryHistoryServiceImpl` always took the owner from
`SecurityContextHolder.getContext().getAuthentication().getName()`. This worked
in these two cases:

- V1 runs on the request thread, where the JWT filter has set the user.
- The in-process executor is wrapped in
  `DelegatingSecurityContextAsyncTaskExecutor`, which copies the submitting
  user's context to the worker thread.

A RabbitMQ listener thread has neither. `getAuthentication()` returns `null`
there.

**Effect in Phase 2.** The SQL ran, and the history save then threw an exception.
`QueryJobProcessor` treated it as an unexpected pipeline error: the job became
`FAILED` with a generic message, `QUERY_FAILED` was emitted, and the message was
acknowledged. The result was not stored on the job.

**Why the Phase 2 tests did not detect it.** The processor tests mock
`QueryService`, and the RabbitMQ consumer tests mock the processor. No Phase 2
test ran the RabbitMQ worker together with the real history service.

**Resolution in M0.** `QueryJob` already stored the owner (`userEmail`). M0 added
`QueryService.executeQuery(request, ownerEmail)` and
`QueryHistoryService.save(ownerEmail, …)`, and the worker passes the owner from
the stored job, in both job modes. V1 keeps reading the owner from the security context. No
temporary login is created on the worker thread.

**Test evidence.** M0's record shows the failure in an integration test
(`QueryJobWorkerOwnershipIntegrationTest`) run before the fix. Saving the query
history threw a `NullPointerException`, because `getAuthentication()` was `null`,
and the job ended `FAILED`. The test used:

- an H2 database and the real query history service
- a worker thread without a security context, standing in for the RabbitMQ
  listener thread
- a mocked RabbitMQ channel for the consumer check; the consumer acknowledged the
  failed job
- mocked prompt building, Gemini calls and SQL execution

The failure was not reproduced with a real broker. With the M0 fix, the same test
passes and the history entry belongs to the job's owner.

**Still outstanding:** checking that the correct owner is stored when running with
a real RabbitMQ broker. M0's changes and test results are in
[`phase-3-m0.md`](phase-3-m0.md).

## Kafka lifecycle events (Step 4)

Kafka carries **what happened**, not **what to do**. It is purely observational
in this phase.

### Topology

| | |
|---|---|
| topic | `query.events` — one topic, 1 partition, 1 replica (local KRaft broker) |
| message | JSON `QueryEvent` — `eventType`, `jobId`, `timestamp`, plus `rowCount` (COMPLETED) or `errorMessage` (FAILED, safe text only) |
| key | `jobId` — all events for one job go to the same partition, which keeps them in the order they are written (see [Not solved yet](#not-solved-yet-deferred)) |
| producer | `KafkaTemplate<String,String>`; failures are logged and swallowed. **M0:** `max.block.ms` is 5 seconds; Phase 2 did not set it, so Kafka's default of 60 seconds applied |
| consumer | one `@KafkaListener` — `QueryLifecycleListener`, group `querypilot-lifecycle` |

`KafkaAutoConfiguration` is excluded by default and `@Import`ed only by
`QueryEventsKafkaConfig`, so **baseline mode has no `KafkaTemplate`, no
producer/consumer factory, and no connection attempt** (verified by
`MessagingDisabledContextTest`).

**M0: separate switch.** In Phase 2, `querypilot.messaging.enabled` controlled both
brokers. Since M0, Kafka events follow `querypilot.events.kafka.enabled`. If it is
not set, it takes the value of `querypilot.messaging.enabled`, so the Phase 2
setting still works. `KafkaEventsCondition` resolves this, and
`KafkaEventsSwitchWiringTest` covers the combinations.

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
    claim job    → emit QUERY_STARTED
    QueryService.executeQuery(...)          ← unchanged NL2SQL pipeline
    markCompleted → emit QUERY_COMPLETED     |   markFailed → emit QUERY_FAILED
```

A Kafka publish failure is logged only — it never changes the `QueryJob`
outcome, never rolls back the transaction, never reaches the API response. It can
cause a delay, however: if Kafka is unavailable, a send can block its caller,
including `POST /api/v1/queries`, for up to `max.block.ms`. **M0** limits this to
5 seconds per send; in Phase 2 it was up to 60 seconds. Startup is also slower
when Kafka events are on and Kafka is down: M0's record measured about 49 seconds,
and describes this as existing Phase 2 behaviour.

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
| on failure | one redelivery → dead-letter queue | publish failure logged, swallowed |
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

**M0:** the processor no longer uses `markRunning` for `PENDING → RUNNING`. The
`WHERE` clause of `claimPending` enforces that transition in the database.

## Invariants (all steps)

1. **The V1 path is the stable baseline.** Phase 2 does not change its endpoint,
   contract or pipeline code.
2. **Every generated SQL statement passes through `SQLValidator` before
   execution.** No path is `LLM → PostgreSQL`. Neither dispatcher nor the
   consumer touches the LLM client, validator, or database client directly —
   they call `QueryJobProcessor` → `QueryService` only. This is an application
   check of keywords and statement shape, not a SQL parser. The database does not
   enforce read-only access: accepted SQL runs on the application's normal
   connection, without a read-only transaction or a restricted role.
3. Phase 2 is **additive**. The V1 synchronous endpoint keeps working, with the
   same contract, after every step.
4. `querypilot.messaging.enabled=false` remains the baseline configuration and
   requires no broker, as long as the Kafka switch is not turned on separately
   (M0). RabbitMQ components are gated with `@ConditionalOnProperty` and Kafka
   components with `KafkaEventsCondition`, each with a conditional autoconfig
   import.

## Configuration

| Property / env | Default | Meaning |
|---|---|---|
| `querypilot.messaging.enabled` / `QUERYPILOT_MESSAGING_ENABLED` | `false` | `true` routes `POST /api/v1/queries` through RabbitMQ. Requires running RabbitMQ. |
| `querypilot.events.kafka.enabled` / `QUERYPILOT_EVENTS_KAFKA_ENABLED` (M0) | follows `querypilot.messaging.enabled` | `true` publishes lifecycle events to Kafka. Requires running Kafka. |
| `spring.rabbitmq.host` / `.port` / `.username` / `.password` | `localhost` / `5672` / `guest` / `guest` | RabbitMQ connection (only when messaging is enabled). |
| `spring.rabbitmq.listener.simple.prefetch` / `.concurrency` / `.max-concurrency` (M0) | `1` / `1` / `2` | Consumer limits for query jobs. |
| `spring.kafka.bootstrap-servers` / `SPRING_KAFKA_BOOTSTRAP_SERVERS` | `localhost:9092` | Kafka connection (only when Kafka events are enabled). |
| `spring.kafka.producer.properties.max.block.ms` / `SPRING_KAFKA_PRODUCER_MAX_BLOCK_MS` (M0) | `5000` | Longest time a send may block when Kafka is unavailable, in milliseconds. |
| `spring.kafka.consumer.group-id` / `SPRING_KAFKA_CONSUMER_GROUP_ID` | `querypilot-lifecycle` | Lifecycle consumer group. |

## Local infrastructure

`docker/docker-compose.yml`:

| Service | Port | Needed for |
|---|---|---|
| `postgres` | 5432 | always (V1 and Phase 2) |
| `rabbitmq` (management UI) | 5672 / 15672 | `querypilot.messaging.enabled=true` |
| `kafka` (KRaft, single node, **no ZooKeeper**), profile `kafka` | 9092 | Kafka events enabled |
| `kafka-ui`, profile `kafka` | 8085 | optional — watch `query.events` during a demo |

**M0: Compose profile.** `docker compose -f docker/docker-compose.yml up -d` starts
`postgres` and `rabbitmq` only. Add `--profile kafka` before `up` to start `kafka`
and `kafka-ui` as well. In Phase 2, all four started together. When running
without the profile, set `QUERYPILOT_EVENTS_KAFKA_ENABLED=false` if messaging is
enabled.

All local, open-source, zero-cost.

### Not solved yet (deferred)

- Durable job recovery beyond one RabbitMQ redelivery + DLQ. No started job is
  resumed after a crash or restart, and the two modes behave differently:
  - **RabbitMQ:** the unacknowledged message is redelivered. A job that had
    already started can then be marked `FAILED`; a job that had not started yet
    can still run.
  - **In-process:** there is no message to redeliver, so the job may stay
    `PENDING` or `RUNNING`.
- Result-size limits — a completed job stores its full result as JSON.
- Transactional outbox / publisher confirms — a RabbitMQ publish that fails
  after the job is persisted marks the job `FAILED`. Without publisher confirms, a
  message that the broker loses leaves the job `PENDING`. A Kafka publish failure
  is logged and the event is simply lost. Kafka event delivery is best-effort.
- Event ordering across producers — `QUERY_REQUESTED` (API thread) and
  `QUERY_STARTED` (consumer thread) share the `jobId` key but are emitted from
  different threads, and sends are asynchronous, so a rare out-of-order append is
  possible, for example with several application instances; timestamps in the
  events help to tell them apart.
- Redelivery while a job is still running
  ([JOB-1](#remaining-limitation-redelivery-while-the-job-is-running-job-1)) — not
  fixed in M0; addressed separately in M2.
- Row limits, a dedicated execution timeout and database-level read-only access
  for generated SQL.
