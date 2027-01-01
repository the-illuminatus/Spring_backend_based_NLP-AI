# Phase 3 — M0: Phase 2 stabilisation

M0 fixes defects and closes risks in the Phase 2 asynchronous query-job path
before any Phase 3 AI capability is built on it. It adds no AI feature and does
not change the V1 synchronous endpoint (`POST /api/v1/query/generate`).

Branch: `feature/phase3-m0-stabilisation` (created from
`feature/phase2-event-driven-nl2sql`). Status: **implemented, automated tests
passing, manual acceptance partially complete, not fully accepted — see
[Acceptance status](#acceptance-status).**

## Summary of changes

| # | Change | Why |
|---|---|---|
| 1 | **Explicit job-owner propagation.** `QueryService.executeQuery(request, ownerEmail)` and `QueryHistoryService.save(ownerEmail, …)` overloads; `QueryJobProcessor` passes the owner read from the persisted `QueryJob`. The RabbitMQ consumer clears the `SecurityContext` in a `finally` block. | **Defect:** a job processed by the RabbitMQ listener thread had no `SecurityContext`, so saving query history threw `NullPointerException` and every RabbitMQ job ended `FAILED`. No temporary authentication is created on worker threads. |
| 2 | **Atomic job claim.** `QueryJobRepository.claimPending` — one conditional `UPDATE … SET status = RUNNING WHERE job_id = ? AND status = PENDING`. | **Risk:** two deliveries of the same job (redelivery, or a duplicate publish) could both read `PENDING` and both run the LLM pipeline. Now at most one worker can claim a job. |
| 3 | **Duplicate delivery of a finished job is acknowledged and ignored.** | **Defect:** a duplicate of a `COMPLETED` / `FAILED` job threw an illegal-transition error, was requeued once and then dead-lettered, with misleading error logs. Now: logged at `INFO`, acked, no events, no pipeline call. |
| 4 | **Separate Kafka switch.** `querypilot.events.kafka.enabled`; unset, it follows `querypilot.messaging.enabled` (resolved in code by `KafkaEventsCondition`, and as a YAML placeholder). | Kafka was coupled to the RabbitMQ switch, so RabbitMQ could not run without Kafka. The default keeps the Phase 2 single-switch behaviour. |
| 5 | **Kafka producer `max.block.ms = 5000`** (`SPRING_KAFKA_PRODUCER_MAX_BLOCK_MS`). | With Kafka unavailable, `KafkaTemplate.send` could block the caller for Kafka's default 60 s. |
| 6 | **RabbitMQ listener: prefetch 1, concurrency 1–2.** | Spring AMQP's default prefetch of 250 would park waiting jobs behind a consumer busy on a long LLM call. |
| 7 | **Kafka and Kafka UI behind the `kafka` Compose profile.** | `docker compose up` now starts PostgreSQL + RabbitMQ only; `--profile kafka` adds Kafka + Kafka UI. |
| 8 | **Backend CI workflow** — `.github/workflows/backend-ci.yml` (Temurin 21, `mvn -B -ntp test`, surefire reports uploaded on failure). | No CI existed. |

### Behaviour that is deliberately unchanged

- V1 synchronous endpoint: still resolves the history owner from the request's
  `SecurityContext` (single-argument `executeQuery`); guarded by
  `V1QueryEndpointRegressionTest` and `QueryServiceImplOwnerTest`.
- RabbitMQ acknowledgement / retry / DLQ semantics for **unfinished** jobs: a
  pipeline failure → job `FAILED` → ack; an infrastructure failure → first
  delivery requeued once → redelivery marks the job `FAILED` and is
  dead-lettered to `query.process.dlq`. A job left `RUNNING` by a crashed
  worker follows this path on redelivery and is **never run twice**. The
  single redelivery re-attempts the work only if the failure happened before
  the job was claimed; after the claim, it always ends `FAILED`. If the message
  is redelivered while another worker is **still running** the job (for
  example, after that worker's connection dropped), the job is marked `FAILED`
  and the other worker's later successful result is discarded, although a
  `SUCCESS` query-history entry was saved. See `phase-2.md`, *Failure handling
  (RabbitMQ)*.
  The case where the first worker is still running is JOB-1, which M0 does not
  fix; see [Known issues](#known-issues-tracked-separately-not-fixed-in-m0).
- Query history is still recorded only for successful executions.
- Kafka event publication is still best-effort (logged and swallowed).

## Switches and run modes

| `querypilot.messaging.enabled` | `querypilot.events.kafka.enabled` | Job transport | Lifecycle events | Infrastructure |
|---|---|---|---|---|
| `false` / unset | unset | in-process executor | none (no-op) | PostgreSQL |
| `true` | unset | RabbitMQ | Kafka | PostgreSQL + RabbitMQ + Kafka (`--profile kafka`) |
| `true` | `false` | RabbitMQ | none (no-op) | PostgreSQL + RabbitMQ |
| `false` / unset | `true` | in-process executor | Kafka | PostgreSQL + Kafka (`--profile kafka`) |

Environment variables: `QUERYPILOT_MESSAGING_ENABLED`,
`QUERYPILOT_EVENTS_KAFKA_ENABLED`.

## Automated test evidence

Command: `cd backend && mvn -B -ntp test` (run offline locally as `mvn -o -q test`).

| Point | Result |
|---|---|
| Baseline on `feature/phase2-event-driven-nl2sql` before M0 | **47 run, 0 failures, 0 errors, 0 skipped** (the earlier plan figure of 48 was a miscount) |
| After M0 | **78 run, 0 failures, 0 errors, 0 skipped** |

New and extended tests (31 added test executions):

| Test class | Tests | Covers |
|---|---|---|
| `QueryJobWorkerOwnershipIntegrationTest` (new) | 3 | Job processed on a thread with no `SecurityContext` completes and records history for its owner; RabbitMQ consumer acks it; no authentication left on the worker thread. |
| `QueryServiceImplOwnerTest` (new) | 3 | V1 path saves history via the context-owner overload only; async path via the explicit-owner overload only; validator runs before execution on both. |
| `QueryJobDeliverySemanticsIntegrationTest` (new, H2) | 13 | Duplicate of a `COMPLETED` / `FAILED` job acked, not reprocessed, no events; two concurrent workers → pipeline runs once (`@RepeatedTest(10)`); job left `RUNNING` by a crash → requeued once, then `FAILED` + dead-lettered, pipeline never re-run. |
| `QueryJobRabbitConsumerTest` (extended) | +1 | No authentication survives on the listener thread after success or failure. |
| `KafkaEventsSwitchWiringTest` (new) | 5 | RabbitMQ on / Kafka off; RabbitMQ off / Kafka on; unset follows messaging switch (on, off, absent); both explicitly on. Exactly one dispatcher and one emitter in every mode. |
| `KafkaEventsConditionTest` (new) | 4 | Resolution rule: explicit wins; unset follows `messaging.enabled`; both unset → disabled; the `application.yml` placeholder resolves correctly. |
| `BrokerClientSettingsTest` (new) | 2 | The real listener container has prefetch 1, concurrency 1–2, `MANUAL` ack; the real Kafka producer factory has `max.block.ms = 5000`. |

These tests use H2, mocks and a mocked AMQP channel. None of them uses a real
broker, PostgreSQL or Gemini. The 78 passing tests were recorded on the M0
branch. CI runs the same `mvn` command on GitHub; its results are in
[Acceptance status](#acceptance-status).

### Reproduction before the fixes

The new tests were run against the code **before** each fix to show that they
detect the defect:

- **Owner propagation** (`QueryJobWorkerOwnershipIntegrationTest`): 3 run,
  2 failed — the job ended `FAILED` with
  `NullPointerException: Cannot invoke "Authentication.getName()" because … getAuthentication() is null`,
  and the RabbitMQ consumer acked a `FAILED` job.
- **Claiming / duplicates** (`QueryJobDeliverySemanticsIntegrationTest`, run
  with the previous in-memory `markRunning()` claim): 13 run, 12 failed — both
  duplicate-delivery tests (message nacked and requeued instead of acked), and
  all 10 concurrent-claim repetitions (neither worker lost the claim: both read
  `PENDING` and both entered the pipeline). The crash-redelivery test passed
  before and after, as intended: those semantics are unchanged.

### Existing tests whose mock wiring changed

Assertions are unchanged; only stubbing changed to follow the new signatures:

- `QueryJobProcessorTest`, `QueryJobLifecycleIntegrationTest` — stub / verify
  `executeQuery(request, owner)` instead of `executeQuery(request)` (owner
  propagation, approved decision D1).
- `QueryJobProcessorTest` — three tests also stub the new
  `QueryJobRepository.claimPending` (atomic claim).

`V1QueryEndpointRegressionTest`, `MessagingDispatchWiringTest` and
`MessagingDisabledContextTest` are unchanged and pass.

## Manual verification

Environment: Windows 11, native PostgreSQL 17 (`localhost:5432`), backend jar
built from this branch, `dev` profile, synthetic users
(`m0-*@querypilot.test`) and a harmless question
(*"How many saved queries are there?"*). Gemini key supplied through the
`GEMINI_API_KEY` environment variable. **Docker is not installed** on the test
machine, so no RabbitMQ or Kafka broker was available.

This section records the original run of December 2026 and is kept as it was.
Later checks with real brokers are in [Acceptance status](#acceptance-status).

| Scenario | Status | Result |
|---|---|---|
| (a) RabbitMQ + Kafka (`--profile kafka`): job `COMPLETED`, history owned by the job owner, 4 lifecycle events | **Not run — blocked** | Docker not available. |
| (b) RabbitMQ on, Kafka off: job `COMPLETED`, no Kafka beans or connection attempts | **Not run — blocked** | Docker not available. |
| Docker Compose validation (`docker compose config`, with / without `--profile kafka`) | **Not run — blocked** | Docker not available. A static structural check of the YAML passed: without a profile → `postgres`, `rabbitmq`; with `--profile kafka` → also `kafka`, `kafka-ui`; no default service depends on a profiled one. |
| (c) In-process mode: job `COMPLETED`, history saved under the job owner | **Passed with `gemini-3.5-flash-lite`; not passed with the default `gemini-flash-latest`** | See below. |
| (d) Kafka events on, Kafka not running: `POST` bounded by `max.block.ms` | **Passed** | See below. |

### (c) In-process mode — attempts

`QUERYPILOT_MESSAGING_ENABLED=false`, Kafka switch unset (→ disabled). Model
changed only through `GEMINI_MODEL`; no application code changed.

| # | `GEMINI_MODEL` | Job outcome | Cause |
|---|---|---|---|
| 1 | `gemini-flash-latest` (default) | `FAILED` — "The AI model request failed. Please try again later." | Gemini HTTP 503 `UNAVAILABLE` ("model is currently experiencing high demand") |
| 2 | `gemini-flash-latest` | `FAILED` — "The AI model did not respond in time. Please try again." | Gemini client timeout before an HTTP response |
| 3 | `gemini-flash-latest` | `FAILED` — "The AI model request failed. Please try again later." | Gemini HTTP 503 `UNAVAILABLE` |
| 4 | `gemini-flash-latest` | `FAILED` — "The AI model did not respond in time. Please try again." | timeout before an HTTP response |
| 5 | `gemini-flash-latest` | `FAILED` — "The AI model did not respond in time. Please try again." | timeout before an HTTP response |
| 6 | `gemini-2.5-flash-lite` | `FAILED` — "The AI model request failed. Please try again later." | Gemini HTTP 404: model "no longer available to new users" |
| 7 | `gemini-3.5-flash-lite` | **`COMPLETED`** | — |

Attempt 7 (2026-12-18): `POST /api/v1/queries` → `202` in 0.11 s;
`PENDING → RUNNING → COMPLETED` in 2.6 s; generated SQL
`SELECT count(*) FROM saved_queries`, 1 row. `GET /api/v1/history` for the
submitting user returned the `SUCCESS` entry for that question — the history
endpoint filters by `user_email`, so the row was saved under the job owner on a
worker thread without a `SecurityContext`. The application log shows the atomic
claim statement executing against PostgreSQL:
`update query_job set status=?,started_at=? where job_id=? and status=?`.

In attempts 1–6 every failure was handled correctly: the job reached `FAILED`
with the curated user-safe message, and no provider text, stack trace or key
appeared in the job or API response. A reachability check (Gemini *list models*,
HTTP 200 in 1.5 s) confirmed the failures came from the default model's
availability, not the network or the key.

### (d) Kafka events enabled, Kafka not running

`QUERYPILOT_MESSAGING_ENABLED=false`, `QUERYPILOT_EVENTS_KAFKA_ENABLED=true`,
nothing listening on `localhost:9092`.

| Observation | Value |
|---|---|
| Application startup | **48.8 s**, versus 7.5–11.2 s in in-process mode with Kafka events disabled. `KafkaAdmin` waits for the broker while creating the `query.events` topic, logs `Could not configure topics`, and startup continues. **This is pre-existing Phase 2 behaviour** (topic creation when Kafka is enabled); it is not introduced by M0. |
| `POST /api/v1/queries` | `202` in **5.14 s** — the `QUERY_REQUESTED` send on the request thread waits up to `max.block.ms` (5 s; previously Kafka's 60 s default). |
| Worker-side events | The job's own events (`QUERY_STARTED`, then `QUERY_COMPLETED` or `QUERY_FAILED`) are each sent from the worker thread and can each wait up to 5 s; observed: `TimeoutException: Topic query.events not present in metadata after 5000 ms`, logged and swallowed. |
| Job | Processed to a terminal state regardless of Kafka (this run ended `FAILED` because of the Gemini timeout above, not because of Kafka). |

Run without Kafka by setting `QUERYPILOT_EVENTS_KAFKA_ENABLED=false` rather than
leaving the switch on with no broker.

## Known limitations (accepted for M0)

| Limitation | Decision |
|---|---|
| In-process jobs are not recovered after a restart: a job can stay `PENDING` / `RUNNING` if the JVM stops (the executor waits 20 s on shutdown). | D3 — a recovery sweeper is planned for M6. |
| A job left `RUNNING` by a crashed RabbitMQ worker is marked `FAILED` on redelivery; it is not resumed. | Unchanged Phase 2 semantics (at-most-once execution). |
| RabbitMQ publish without publisher confirms: a publish that is lost after the job is saved leaves the job `PENDING`. A publish that **throws** still marks the job `FAILED`. | D7 — publisher confirms deferred. |
| Kafka events are best-effort: lost when Kafka is unavailable. | Unchanged Phase 2 design. |
| Slow startup when Kafka events are enabled but Kafka is down (≈ 49 s). | Pre-existing; documented, not changed in M0. |
| Poison-message behaviour under `MANUAL` ack is covered by unit tests with a mocked `Channel`, not against a real broker. | Checked once by hand later: a real broker dead-lettered a malformed message (E7, see [Acceptance status](#acceptance-status)). Testcontainers is not introduced in M0. |

## Review outcome and open items (2026-12-25)

M0 was reviewed before commit; the review report and evidence are kept outside
the repository with the project's spike evidence (`M0-REVIEW-REPORT.md`).
**Approval scope:** the project owner approved these changes for a **local
commit only**. This is **not** approval to push, merge or deploy, and in
particular **not production deployment approval**.

**Update:** the M0 branch was later pushed to GitHub at commit `41a6649`, which
is also tagged `phase3-m0`. Publishing it did not make M0 fully accepted, and it
is not a deployment approval.

### Known issues (tracked separately; not fixed in M0)

All four were already in the Phase 2 code and are kept unchanged by M0.

**Update on JOB-1:** on 2026-12-26 it was also reproduced with a real RabbitMQ
broker on the M0 code (Spring Boot 3.2.4), with two active consumers. The
evidence is kept outside the repository. The fix (commit `65703a0`) was developed
separately and merged into the M2 branch on 2026-12-31 (PR #24, merge commit
`adcbe82`). **M0 does not contain it.** The table below describes M0.

| ID | Severity | Issue | Location |
|---|---|---|---|
| JOB-1 | Medium | A redelivery that arrives while the first worker is still running marks the job `FAILED`; the first worker's later successful result is discarded, although a `SUCCESS` history entry was saved (reproduced in the M0 review with H2 and a mocked AMQP channel; for the real broker, see the update above). | `QueryJobProcessor.claim`, `QueryJobRabbitConsumer.onQueryCommand` |
| JOB-2 | Low | The single redelivery re-attempts the work only if the failure happened before the claim; after the claim it always ends `FAILED` + dead-lettered. | `QueryJobProcessor.process`, `QueryJobRabbitConsumer.onQueryCommand` |
| JOB-3 | Low | Job status and query history can disagree: history `SUCCESS` is saved inside the pipeline before `markCompleted`, so a later completion failure leaves the job `FAILED` with a `SUCCESS` history entry. | `QueryServiceImpl.executeQuery(request, ownerEmail)`, `QueryJobProcessor.process` |
| JOB-4 | Low | `COMPLETED` / `FAILED` transitions are unconditional read-modify-write (no `@Version`, no status condition), so concurrent terminal transitions are last-writer-wins. Only the claim is atomic. | `QueryJobProcessor.transition`, `QueryJob` |

### Outstanding security remediation (not addressed by M0)

| ID | Severity | Item | Planned remediation |
|---|---|---|---|
| SEC-1 | High (Critical if deployed as is) | Generated SQL (V1 and async) runs through the application's single `DataSource` on the application database (`querypilot`), in the local `dev` setup as the PostgreSQL superuser `postgres`, with autocommit. The keyword denylist in `DefaultSQLValidator` accepts reads of `users` and all users' history, `SELECT … INTO`, and superuser functions such as `pg_read_file`. | M3: `TargetSqlExecutor` as `qp_reader` on `querypilot_target` (plan §8.2); moving V1 onto it requires gate G1 (Q1), not yet approved. |
| SEC-2 | Medium | No statement timeout, row limit or read-only transaction for generated SQL; all rows are loaded into memory. | M3: database- and driver-level limits (plan §8.2). |

## Acceptance status

Updated on 2027-01-01. **M0 is a completed implementation milestone, but it is
not fully accepted.** The CI, Compose and broker results below are for the M0
commit `41a6649` (Spring Boot 3.2.4), which the tag `phase3-m0` marks. Scenarios
(c) and (d) were run on the M0 branch before that commit. None of these results
covers a later merge of M0 into another branch. This update is a later
documentation change, so the tagged version of this file still has the old list.

The broker tests were run on the M0 code while M2 was being prepared, as its
3.2.4 baseline. Their evidence is kept outside the repository, so it cannot be
checked from here: E7 (2026-12-26, RabbitMQ only) and AC-2
(2026-12-29, RabbitMQ and Kafka together). Both used a stub model, not Gemini,
and separate containers, not the Compose file.

### Passed

| Check | Result |
|---|---|
| CI on GitHub | `backend-ci` passed for `41a6649` on 2026-12-29 ([branch, run 52448817040](https://github.com/the-illuminatus/Spring_backend_based_NLP-AI/actions/runs/52448817040)) and on 2027-01-01 ([tag, run 53115284971](https://github.com/the-illuminatus/Spring_backend_based_NLP-AI/actions/runs/53115284971)). |
| Compose file | `docker compose config` accepts it (2027-01-01). Services: `postgres` and `rabbitmq`; with `--profile kafka` also `kafka` and `kafka-ui`. The containers were not started from it. |
| (d) Kafka events on, Kafka not running | Passed in the original run, see [above](#d-kafka-events-enabled-kafka-not-running). |
| Malformed message on a real broker | Dead-lettered, and the queue keeps working (E7). |

### Partially covered

| Scenario | Shown | Not shown |
|---|---|---|
| (a) RabbitMQ and Kafka | AC-2, on PostgreSQL: 41 of 41 checks. All 137 jobs reached the expected final state (126 `COMPLETED`, 11 expected `FAILED`), with one history row per successful query and no missing or duplicate event. A successful job sent `QUERY_REQUESTED → QUERY_STARTED → QUERY_COMPLETED`, keyed by `jobId`. The dead-letter queue stayed empty. | That the history row belongs to the job owner; a real Gemini call; the Compose setup. |
| (b) RabbitMQ on, Kafka off | E7: 11 of 11 tests, including a job from `POST` to `COMPLETED`. Kafka does not appear in the log. `KafkaEventsSwitchWiringTest` checks that QueryPilot creates no Kafka beans. | The same as for (a), and PostgreSQL: E7 used H2. |
| (c) In-process mode | `COMPLETED` with `gemini-3.5-flash-lite`, and the history row belonged to the job owner. | The default model `gemini-flash-latest`: five attempts failed with HTTP 503 or a timeout. |

### Outstanding acceptance checks

M0 is not fully accepted until checks 1 and 2 are run and recorded here.

1. **History owner with a real broker.** The broker tests found history rows
   by question and did not check `user_email`. This is the end-to-end check of
   the RabbitMQ owner fix. So far the owner is verified by automated tests with
   a mocked AMQP channel (`QueryJobWorkerOwnershipIntegrationTest`) and by
   scenario (c), which does not use RabbitMQ.
2. **One run of (a) and (b) as first planned:** brokers and PostgreSQL started
   with `docker compose up -d`, with and without `--profile kafka`, and a real
   Gemini call.
3. *(Optional)* Scenario (c) with `gemini-flash-latest`.
