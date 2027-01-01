# QueryPilot — Spring Boot NL2SQL Platform

![Java](https://img.shields.io/badge/Java-21-orange)
![Spring Boot](https://img.shields.io/badge/Spring%20Boot-3.2.4-brightgreen)
![Angular](https://img.shields.io/badge/Angular-19-red)
![Messaging](https://img.shields.io/badge/RabbitMQ%20%2B%20Kafka-optional-blue)
![Tests](https://img.shields.io/badge/tests-195%20passed%2C%2024%20skipped-success)
![License](https://img.shields.io/badge/License-MIT-blue)

QueryPilot turns natural-language questions into SQL: a Spring Boot backend grounds a prompt in live PostgreSQL metadata, Google Gemini generates a candidate `SELECT`, that SQL is validated, and only then is it executed read-only against PostgreSQL. An Angular 19 client sits on the JWT-secured REST API.

**V1** is the stable synchronous application. **Phase 2** is an *additive* enhancement that adds an asynchronous, event-driven path — **RabbitMQ** for work dispatch and **Kafka** for lifecycle events — behind a single feature flag. Phase 2 **does not replace V1**: the synchronous endpoint is unchanged, and with messaging disabled the application runs with PostgreSQL alone. All infrastructure is designed to run locally (Docker Compose); there is no cloud or Kubernetes requirement.

> `main` = stable V1 baseline · `feature/phase2-event-driven-nl2sql` = Phase 2 implementation (not merged into `main`).
>
> This branch (`feature/phase3-m2-platform-migration`) runs on **Spring Boot 4.2.1**. Other parts of this README still describe the Spring Boot 3.2.4 baseline. See [JOB-1 + M2 integration](#job-1--m2-integration-validation).

---

## Key Features

| Area | Feature |
|---|---|
| **Application** | Java 21 · Spring Boot 3.2.4 layered REST API · Angular 19 + Material client · centralized `@RestControllerAdvice` error handling · uniform `ApiResponse<T>` envelope · OpenAPI / Swagger UI |
| **NL2SQL** | Live PostgreSQL metadata discovery · metadata-grounded Prompt Engine · Google Gemini generation via a provider-neutral `LLMClient` · keyword/shape SQL validation (single read-only `SELECT`) · read-only execution via a provider-neutral `DatabaseClient` · per-user query history · saved queries · CSV / Excel export |
| **Phase 2 messaging** | `QueryJob` entity + state machine · async API (`POST /api/v1/queries`, `GET /api/v1/queries/{id}`) · in-process executor fallback · RabbitMQ work queue (`query.process`) with **manual acknowledgement**, single redelivery, and a dead-letter queue · Kafka lifecycle events (`query.events`, JSON, keyed by `jobId`) · one Kafka consumer (lifecycle projection) · `querypilot.messaging.enabled` (RabbitMQ) and `querypilot.events.kafka.enabled` (Kafka, defaults to the former) feature flags · local Docker Compose stack (KRaft Kafka behind the `kafka` profile, no ZooKeeper) |
| **Security** | Stateless JWT filter chain · every endpoint except `/auth/**` and Swagger requires a bearer token · BCrypt password hashing · `QueryJob` reads are owner-scoped · LLM output always passes `SQLValidator` before execution · broker payloads carry metadata only (no SQL, no credentials, no result rows) |
| **Testing** | 219 automated tests, 24 of which need PostgreSQL credentials (JUnit 5, Mockito, H2, `ApplicationContextRunner`) · V1 regression test · state-machine, ownership, worker-owner propagation, atomic job claim / duplicate delivery, ack/retry/DLQ, event-publishing, switch-wiring and broker-disabled coverage · backend CI workflow · a real local PostgreSQL + RabbitMQ + Kafka smoke test (Phase 2) |

---

## Architecture Overview

*(Diagram 1 — overall system.)*

```mermaid
flowchart TB
    UI["Angular 19 (Material) client"]

    subgraph API["Spring Boot 3.2.4 REST API — JWT secured"]
      QC["QueryController<br/>POST /api/v1/query/generate  (V1, synchronous)"]
      QJC["QueryJobController<br/>POST /api/v1/queries · GET /api/v1/queries/{id}  (V2, async)"]
    end

    subgraph CORE["NL2SQL core — shared, unchanged by Phase 2"]
      QS["QueryService"]
      PIPE["PromptService then GeminiClient then SQLValidator then QueryExecutionService"]
    end

    subgraph MSG["Phase 2 messaging — RabbitMQ when querypilot.messaging.enabled=true; Kafka when querypilot.events.kafka.enabled (defaults to the same)"]
      JOB["QueryJob (PostgreSQL)"]
      RMQ["RabbitMQ — queue query.process"]
      PROC["QueryJobProcessor"]
      KAFKA["Kafka — topic query.events"]
      LIS["QueryLifecycleListener"]
    end

    GEM["Google Gemini API"]
    PG[("PostgreSQL")]

    UI --> QC --> QS
    UI --> QJC --> JOB --> RMQ --> PROC --> QS
    PROC -->|lifecycle events| KAFKA --> LIS
    QS --> PIPE
    PIPE --> GEM
    PIPE --> PG
    QS --> PG
    JOB -.->|"in-process fallback when messaging disabled"| PROC
```

---

## V1 — Stable Synchronous Baseline

The original application is fully intact and independently runnable. One HTTP call performs the whole pipeline and returns the result inline.

**Endpoint:** `POST /api/v1/query/generate` — **unchanged by Phase 2**, never routed through `QueryJob`.

*(Diagram 2 — V1 synchronous NL2SQL flow.)*

```mermaid
flowchart TD
    A["Angular client"] --> B["POST /api/v1/query/generate  (JWT)"]
    B --> C["QueryController.generate"]
    C --> D["QueryServiceImpl.executeQuery"]
    D --> E["PromptService — metadata-grounded prompt"]
    E --> F["LLMClient then GeminiClient then Google Gemini"]
    F --> G["SQLValidator.validate — single read-only SELECT"]
    G --> H["QueryExecutionService then PostgreSQL (JdbcTemplate)"]
    H --> I["QueryHistoryService.save (SUCCESS)"]
    I --> J["200 · ApiResponse of QueryExecutionResponse"]
```

---

## V2 — Additive Asynchronous / Event-Driven Enhancement

`POST /api/v1/queries` accepts a question, persists a `QueryJob`, hands the work to **RabbitMQ**, and returns `202` immediately. A consumer runs the **same** `QueryService` pipeline; the client polls `GET /api/v1/queries/{id}`. Separately, each lifecycle transition is published to **Kafka** and observed by one consumer.

- **RabbitMQ = work / command dispatch** — a worker performs the job and drives `QueryJob` state.
- **Kafka = lifecycle / event stream** — consumers observe; Kafka never runs SQL or changes job state.
- **`QueryService` remains the NL2SQL core** — it is reused, never duplicated.
- **V1 remains independently runnable** — with `querypilot.messaging.enabled=false` (default) and the Kafka switch unset, no broker is contacted.
- **Kafka is switched separately (Phase 3 / M0)** — `querypilot.events.kafka.enabled` turns lifecycle events on or off independently of RabbitMQ; when unset it follows `querypilot.messaging.enabled`. See [`docs/architecture/phase-3-m0.md`](docs/architecture/phase-3-m0.md).

*(Diagram 3 — V2 asynchronous / event-driven flow.)*

```mermaid
flowchart TD
    CL["Client"] --> P["POST /api/v1/queries  (JWT)"]
    P --> S["QueryJobServiceImpl.submit"]
    S --> DB1["Persist QueryJob — status PENDING"]
    S --> EV1["Emit QUERY_REQUESTED"]
    S --> DISP["RabbitQueryJobDispatcher"]
    S --> R202["202 Accepted + jobId + Location"]

    DISP -->|"QueryCommand: jobId + question"| Q["RabbitMQ queue: query.process"]
    Q --> CONS["QueryJobRabbitConsumer  (manual ack)"]
    CONS --> PROC["QueryJobProcessor.process"]
    PROC --> DB2["QueryJob -> RUNNING"]
    PROC --> EV2["Emit QUERY_STARTED"]
    PROC --> QS["existing QueryService.executeQuery"]
    QS --> GEM["PromptService -> Gemini -> SQLValidator -> QueryExecutionService -> PostgreSQL"]
    PROC --> DB3["QueryJob -> COMPLETED or FAILED"]
    PROC --> EV3["Emit QUERY_COMPLETED or QUERY_FAILED"]
    CONS --> ACK["basicAck — only after terminal state persisted"]

    EV1 --> K["Kafka topic: query.events  (key = jobId)"]
    EV2 --> K
    EV3 --> K
    K --> LIS["QueryLifecycleListener — logs + in-memory projection"]

    CL --> GET["GET /api/v1/queries/{id}  — poll status/result"]
```

### V1 vs V2 boundary

*(Diagram 8 — architecture boundary.)*

```mermaid
flowchart TB
    subgraph V1["V1 — always available (PostgreSQL only)"]
      A1["POST /api/v1/query/generate"] --> A2["QueryController -> QueryService (synchronous)"] --> A3["result in one HTTP response"]
    end

    subgraph SHARED["Shared NL2SQL core — identical code on both paths"]
      S1["QueryService -> PromptService -> Gemini -> SQLValidator -> QueryExecutionService -> PostgreSQL"]
    end

    subgraph V2["V2 — only when querypilot.messaging.enabled=true"]
      B1["POST /api/v1/queries"] --> B2["QueryJob + RabbitMQ + QueryJobProcessor"] --> B3["poll GET /api/v1/queries/{id}"]
      B4["lifecycle -> Kafka query.events -> QueryLifecycleListener"]
    end

    A2 --> S1
    B2 --> S1
```

---

## NL2SQL Security Boundary

LLM output is treated as an **untrusted candidate**. It cannot reach PostgreSQL without passing `SQLValidator` (`DefaultSQLValidator`: first keyword must be `SELECT`, no multiple statements, no comment tokens, no DML/DDL keywords). Execution then happens through `QueryExecutionService` / `DatabaseClient`. The **validator — not the LLM — is the boundary.**

*(Diagram 4 — NL2SQL security boundary.)*

```mermaid
flowchart TD
    NL["Natural-language question"] --> PR["PromptService + live PostgreSQL metadata"]
    PR --> LLM["Gemini — generates candidate SQL"]
    LLM --> SQL["Generated SQL — candidate only, cannot execute yet"]
    SQL --> VAL["SQLValidator — reject unless single read-only SELECT"]
    VAL -->|rejected| ERR["InvalidSqlException -> safe user-facing error"]
    VAL -->|accepted| EXE["QueryExecutionService"]
    EXE --> PG[("PostgreSQL")]

    subgraph V2N["V2 reuses the exact same path"]
      W["RabbitMQ worker -> QueryJobProcessor"] --> QS2["existing QueryService"]
      QS2 --> VAL
    end
```

- There is **no `LLM -> PostgreSQL`** path anywhere in the codebase.
- The async classes (`QueryJobProcessor`, dispatchers, the RabbitMQ consumer) depend on `QueryService` only — they never reference `LLMClient`, `SQLValidator`, `DatabaseClient`, or `JdbcTemplate` directly.
- The Kafka classes (`KafkaQueryEventEmitter`, `QueryLifecycleListener`) touch only `QueryEvent`.

---

## Asynchronous Query Lifecycle

*(Diagram 6 — sequence of the actual implementation.)*

```mermaid
sequenceDiagram
    actor C as Client
    participant API as Spring Boot API
    participant PG as PostgreSQL
    participant MQ as RabbitMQ query.process
    participant W as QueryJobProcessor
    participant CORE as existing QueryService
    participant K as Kafka query.events

    C->>API: POST /api/v1/queries { question }
    API->>PG: persist QueryJob (PENDING)
    API->>K: QUERY_REQUESTED (key = jobId)
    API->>MQ: QueryCommand (jobId, question)
    API-->>C: 202 Accepted + jobId + Location

    MQ->>W: deliver QueryCommand
    W->>PG: QueryJob -> RUNNING
    W->>K: QUERY_STARTED
    W->>CORE: executeQuery(question)
    CORE->>CORE: PromptService -> Gemini -> SQLValidator -> QueryExecutionService
    CORE->>PG: read-only SELECT
    CORE-->>W: result or exception
    alt success
        W->>PG: QueryJob -> COMPLETED (result stored as JSON)
        W->>K: QUERY_COMPLETED
    else failure
        W->>PG: QueryJob -> FAILED (safe message)
        W->>K: QUERY_FAILED
    end
    W-->>MQ: basicAck (only after terminal state persisted)

    C->>API: GET /api/v1/queries/{jobId}
    API->>PG: load QueryJob (owner-scoped)
    API-->>C: status + result / error
```

---

## QueryJob

`com.querypilot.query.job.QueryJob` — a JPA entity persisted in PostgreSQL.

- **`jobId`** is a `UUID` — the public identifier used in the API. The numeric primary key is internal.
- **Ownership** — `userEmail` is taken from the JWT `SecurityContext` at submit time; `GET` returns `404` for a job the caller does not own (identical to an unknown id — no existence leak). Workers never rely on a `SecurityContext`: `QueryJobProcessor` passes the persisted owner explicitly to `QueryService`, so query history is recorded for the job owner on any thread (Phase 3 / M0 fix).
- **Timestamps** — `createdAt`, `startedAt`, `completedAt`.
- **Completed jobs** store the full result as JSON (`result_json`); it is returned only by the authenticated, owner-scoped `GET`.
- **Failed jobs** store a safe, curated user-facing message (never a raw provider or database error, never a stack trace).
- **Illegal status transitions are rejected in the entity itself** — state changes only via `markRunning()` / `markCompleted()` / `markFailed()`, each guarded by `QueryJobStatus.canTransitionTo(...)`; there is no public `setStatus`.

*(Diagram 5 — QueryJob lifecycle.)*

```mermaid
stateDiagram-v2
    [*] --> PENDING: POST /api/v1/queries
    PENDING --> RUNNING: worker picks up the job
    PENDING --> FAILED: never dispatched (executor rejected / publish failed)
    RUNNING --> COMPLETED: QueryService returned a result
    RUNNING --> FAILED: LLM / validation / execution error
    COMPLETED --> [*]
    FAILED --> [*]
```

**Endpoints**

| Method + path | Behaviour |
|---|---|
| `POST /api/v1/queries` | Body `{ "question": "..." }`. Returns `202 Accepted`, `Location` header, `{ jobId, status: PENDING, createdAt, statusUrl }`. No SQL, no result. |
| `GET /api/v1/queries/{id}` | `PENDING` / `RUNNING` → timestamps only · `COMPLETED` → `result` (same shape as the V1 response) · `FAILED` → safe `errorMessage`. |

> **SSE / live streaming is not implemented.** Clients poll `GET /api/v1/queries/{id}`.

---

## RabbitMQ — Work Dispatch

RabbitMQ carries the imperative "process this job". It is **not** the lifecycle-event stream.

*(Diagram 7 — RabbitMQ topology.)*

```mermaid
flowchart LR
    SB["Spring Boot"] --> D["RabbitQueryJobDispatcher"]
    D -->|"JSON QueryCommand — correlationId = jobId"| Q["queue: query.process  (durable)"]
    Q --> L["QueryJobRabbitConsumer — @RabbitListener, MANUAL ack"]
    L --> P["QueryJobProcessor -> existing QueryService"]
    L -->|"ack after terminal state persisted"| Q
    L -->|"infra failure, 1st delivery: nack + requeue"| Q
    Q -->|"infra failure again: dead-letter"| DLQ["queue: query.process.dlq  (passive, no consumer)"]
```

| Concern | Implementation |
|---|---|
| Queue | `query.process` (durable). No custom exchange — publish via the default exchange with routing key = queue name. |
| Recheck queue (JOB-1) | `query.process.recheck` (durable). Holds deliveries of a job that another worker is processing; after a TTL they return to `query.process`. No consumer. |
| Dead-letter queue | `query.process.dlq` (durable). Configured via queue args (`x-dead-letter-routing-key`). Passive — inspected via the management UI. |
| Message | `QueryCommand` record — `{ jobId, question }`, JSON (`Jackson2JsonMessageConverter`). `correlationId` = `jobId`. |
| Acknowledgement | Manual (`ackMode = "MANUAL"`). `basicAck` is called **only after** `QueryJobProcessor.process` returns and the terminal `QueryJob` state is persisted. A business/LLM failure is caught inside `process` → job `FAILED` → **acked** (retrying would not help). |
| Job claim | Atomic: one conditional `UPDATE … SET status = RUNNING WHERE job_id = ? AND status = PENDING`, so of concurrent deliveries only one runs the pipeline. A duplicate delivery of a job that is already `COMPLETED` / `FAILED` is **acked and ignored** (no events, no re-run). A duplicate of a job that is still `RUNNING` never changes the job: it is parked and rechecked; only after about 10 minutes (configurable) is the job presumed abandoned → `FAILED` + dead-lettered. |
| Consumer limits | `prefetch = 1`, `concurrency = 1`, `max-concurrency = 2` (`spring.rabbitmq.listener.simple.*`) — one unacknowledged job per consumer. |
| Retry / DLQ | On an exception that escapes `process` (an infrastructure failure) before the job is claimed: first delivery → `basicNack(requeue = true)` (one redelivery); a redelivered message → mark job `FAILED` + `basicNack(requeue = false)` → dead-lettered. After the claim: the worker marks the job `FAILED` and dead-letters at once. Single redelivery driven by the AMQP `redelivered` flag — no Spring Retry, no backoff. |

---

## Kafka — Lifecycle Events

Kafka carries "this happened" — for observation, not execution.

*(Diagram 9 — Kafka lifecycle-event flow.)*

```mermaid
flowchart LR
    subgraph SRC["QueryJob lifecycle (producer side)"]
      R["submit -> QUERY_REQUESTED"]
      ST["markRunning -> QUERY_STARTED"]
      CF["markCompleted / markFailed -> QUERY_COMPLETED / QUERY_FAILED"]
    end
    R --> EM["KafkaQueryEventEmitter<br/>JSON · key = jobId"]
    ST --> EM
    CF --> EM
    EM --> T["Kafka topic: query.events<br/>1 partition · KRaft · no ZooKeeper"]
    T --> G["consumer group: querypilot-lifecycle"]
    G --> LIS["QueryLifecycleListener<br/>parse -> log -> bounded in-memory projection (1000 jobs, LRU)"]
```

| Concern | Implementation |
|---|---|
| Topic | `query.events` — `NewTopic`, 1 partition, 1 replica. |
| Events | `QUERY_REQUESTED`, `QUERY_STARTED`, `QUERY_COMPLETED` (carries `rowCount`), `QUERY_FAILED` (carries the safe message). |
| Message | `QueryEvent` record — `{ eventType, jobId, timestamp, rowCount?, errorMessage? }`, JSON, `@JsonInclude(NON_NULL)`. |
| Key | `jobId` — all events for one query go to the same partition. This does not guarantee their lifecycle order (see *Current Limitations*). |
| Consumer | One `@KafkaListener` (`QueryLifecycleListener`), group `querypilot-lifecycle`, `auto-offset-reset = earliest`. Logs each event and keeps the latest event per job in a bounded in-memory map. Never runs SQL, calls Gemini, or mutates `QueryJob`. |
| Send failures | Logged and swallowed — they never affect the `QueryJob` outcome or the API response (**best-effort delivery**). With Kafka unavailable, each send waits at most `max.block.ms = 5000` ms before failing. |
| Switch | `querypilot.events.kafka.enabled` (`QUERYPILOT_EVENTS_KAFKA_ENABLED`); unset → follows `querypilot.messaging.enabled`. When off, `NoOpQueryEventEmitter` is active and no Kafka bean exists. |

**Not used:** ZooKeeper, Avro, Schema Registry, Kafka Streams, Kafka Connect.

---

## RabbitMQ vs Kafka

| Concern | RabbitMQ | Kafka |
|---|---|---|
| Role | Work / command dispatch | Lifecycle / event stream |
| Main object | `query.process` queue (+ `query.process.dlq`) | `query.events` topic |
| Consumer behaviour | A worker **performs** the job | A consumer **observes** events |
| Drives `QueryJob` state | **Yes** (via `QueryJobProcessor`) | **No** |
| Payload | `QueryCommand { jobId, question }` | `QueryEvent { eventType, jobId, timestamp, rowCount?, errorMessage? }` |
| Retry behaviour | One redelivery → dead-letter queue | Best-effort publish (failure logged, event dropped) |
| Key | `correlationId` = `jobId` | `jobId` |

---

## API Reference

Base path `/api/v1`. Every endpoint except `/auth/**` and Swagger requires `Authorization: Bearer <jwt>`.

| Method + path | Purpose |
|---|---|
| `POST /auth/register` | Create a user account |
| `POST /auth/login` | Obtain a JWT access token |
| **`POST /query/generate`** | **V1 — synchronous** NL2SQL: generate, validate, execute, return the result inline |
| `POST /query/export/csv` · `POST /query/export/excel` | Run a question and download the result as CSV / XLSX |
| **`POST /queries`** | **V2 — asynchronous**: create a `QueryJob`, return `202` + `jobId` |
| **`GET /queries/{id}`** | **V2 — asynchronous**: poll a job's status / result |
| `GET /history` · `GET /history/{id}` · `DELETE /history/{id}` | Per-user query history |
| `POST /saved-queries` · `GET /saved-queries` · `GET /saved-queries/{id}` · `PUT /saved-queries/{id}` · `DELETE /saved-queries/{id}` | Saved queries |
| `GET /metadata/schemas` · `GET /metadata/schemas/{schema}` · `GET /metadata/tables/{schema}/{table}` · `GET /metadata/health` | Live PostgreSQL metadata discovery |
| `POST /prompt/build` | Build the metadata-grounded prompt for a question (no LLM call) |
| Swagger UI | `http://localhost:8080/swagger-ui/index.html` · OpenAPI: `/v3/api-docs` |

---

## Data & Persistence

PostgreSQL is the single application datastore. JPA entities:

| Entity | Table | Purpose |
|---|---|---|
| `User` | `users` | Accounts (BCrypt password hash, role, provider) |
| `QueryHistory` | `query_history` | One row per successful V1 execution, per user |
| `SavedQuery` | `saved_queries` | User-saved questions/SQL, independent of history |
| `QueryJob` | `query_job` | Phase 2 async job — `jobId` (UUID), owner, status, `result_json`, `error_message`, timestamps |

Schema is created by Hibernate (`ddl-auto: update` in dev, `create-drop` on H2 for tests). Tests use an in-memory H2 database in PostgreSQL-compatibility mode.

---

## Local Infrastructure (Docker Compose)

`docker/docker-compose.yml`:

| Service | Image | Ports | Notes |
|---|---|---|---|
| `postgres` | `postgres:16-alpine` | `5432` | DB `querypilot`, user/password `postgres` / `postgres`, named volume, healthcheck |
| `rabbitmq` | `rabbitmq:3.13-management-alpine` | `5672`, `15672` | Management UI on `15672`. Queues are created by the app (`RabbitAdmin`), not pre-declared. |
| `kafka` | `apache/kafka:3.8.0` | `9092` | **Profile `kafka`.** KRaft mode — single node, no ZooKeeper. `replication.factor = 1`. |
| `kafka-ui` | `provectuslabs/kafka-ui:v0.7.2` | `8085` → `8080` | **Profile `kafka`.** Optional — for watching `query.events` during a demo. Not required by the app. |

`docker compose up -d` starts PostgreSQL + RabbitMQ; add `--profile kafka` to also start Kafka and Kafka UI (and use `--profile kafka down` to stop them).

### Baseline mode — `querypilot.messaging.enabled=false` (default), Kafka switch unset

- PostgreSQL required. **RabbitMQ and Kafka are not required.**
- `RabbitAutoConfiguration` and `KafkaAutoConfiguration` are excluded and only imported by the RabbitMQ / Kafka configs when their switch is on → no connection factory, no `KafkaTemplate`, **no broker connection attempt**.
- The async API still works via `InProcessQueryJobDispatcher` (a bounded `ThreadPoolTaskExecutor`); lifecycle events are dropped (`NoOpQueryEventEmitter`).

### Enhanced mode — `querypilot.messaging.enabled=true`

- PostgreSQL + RabbitMQ + Kafka required (Kafka UI optional) — start Compose with `--profile kafka`.
- `RabbitQueryJobDispatcher` + `QueryJobRabbitConsumer` + `KafkaQueryEventEmitter` + `QueryLifecycleListener` become active; the in-process dispatcher and no-op emitter are not created.

### RabbitMQ only — `querypilot.messaging.enabled=true`, `querypilot.events.kafka.enabled=false`

- PostgreSQL + RabbitMQ required; Compose without a profile.
- RabbitMQ dispatch and consumer are active; lifecycle events are not published (`NoOpQueryEventEmitter`), no Kafka bean exists.

If the Kafka switch is on but Kafka is not running, the application still starts and works, but startup takes about 49 s (topic creation times out — pre-existing behaviour) and each lifecycle event can delay its caller by up to 5 s. Set `QUERYPILOT_EVENTS_KAFKA_ENABLED=false` instead.

---

## Configuration

Environment variables (defaults shown; use your own secrets):

```bash
# Phase 2 switches
QUERYPILOT_MESSAGING_ENABLED=false          # RabbitMQ job transport
# QUERYPILOT_EVENTS_KAFKA_ENABLED=          # Kafka lifecycle events; unset = follow QUERYPILOT_MESSAGING_ENABLED

# RabbitMQ (only used when messaging enabled)
SPRING_RABBITMQ_HOST=localhost
SPRING_RABBITMQ_PORT=5672
SPRING_RABBITMQ_USERNAME=guest
SPRING_RABBITMQ_PASSWORD=guest

# RabbitMQ listener limits
SPRING_RABBITMQ_LISTENER_SIMPLE_PREFETCH=1
SPRING_RABBITMQ_LISTENER_SIMPLE_CONCURRENCY=1
SPRING_RABBITMQ_LISTENER_SIMPLE_MAX_CONCURRENCY=2

# Kafka (only used when Kafka events are enabled)
SPRING_KAFKA_BOOTSTRAP_SERVERS=localhost:9092
SPRING_KAFKA_CONSUMER_GROUP_ID=querypilot-lifecycle
SPRING_KAFKA_PRODUCER_MAX_BLOCK_MS=5000

# Database (dev profile: URL/username default to localhost/postgres; password is required)
SPRING_DATASOURCE_URL=jdbc:postgresql://localhost:5432/querypilot
SPRING_DATASOURCE_USERNAME=postgres
SPRING_DATASOURCE_PASSWORD=<your-postgres-password>

# Auth (dev profile has an insecure fallback; set a real one for anything real)
JWT_SECRET=<hs256-signing-secret>
JWT_EXPIRATION=900000
JWT_ISSUER=QueryPilot

# LLM
GEMINI_API_KEY=<google-gemini-api-key>
GEMINI_MODEL=gemini-flash-latest

# Misc
SERVER_PORT=8080
SPRING_PROFILES_ACTIVE=dev
```

Secrets are never committed; `.env` is gitignored.

---

## Local Setup

### V1 (baseline — PostgreSQL only)

```bash
# from the repository root
cd backend

SPRING_DATASOURCE_PASSWORD=<your-postgres-password> \
JWT_SECRET=<hs256-secret> \
GEMINI_API_KEY=<gemini-key> \
mvn spring-boot:run
```

The API starts on `http://localhost:8080`. Swagger UI: `http://localhost:8080/swagger-ui/index.html`.

### V2 (enhanced — with brokers)

```bash
# from the repository root
docker compose -f docker/docker-compose.yml --profile kafka up -d   # postgres + rabbitmq + kafka + kafka-ui

cd backend
QUERYPILOT_MESSAGING_ENABLED=true \
SPRING_DATASOURCE_PASSWORD=postgres \
JWT_SECRET=<hs256-secret> \
GEMINI_API_KEY=<gemini-key> \
mvn spring-boot:run
```

- RabbitMQ Management UI: `http://localhost:15672` (`guest` / `guest`)
- Kafka UI: `http://localhost:8085`

RabbitMQ without Kafka: `docker compose -f docker/docker-compose.yml up -d` (no profile) and run the backend with `QUERYPILOT_MESSAGING_ENABLED=true QUERYPILOT_EVENTS_KAFKA_ENABLED=false`.

### Frontend

```bash
cd frontend
npm install
npm start          # ng serve on http://localhost:4200
```

The dev server proxies `/api` to `http://localhost:8080` (see `frontend/proxy.conf.json`).

---

## Testing

```bash
cd backend
mvn -B -ntp clean test
```

**Current result: 219 tests · 195 passed · 0 failed · 24 skipped** (local run on the integrated code; Phase 2 baseline: 47).

The 24 skipped tests are all in `JdbcDateTimePostgresContractTest`. They need PostgreSQL credentials (`QP_PROBE_PG_PASSWORD`) and are skipped without them, in CI too. They were run separately against an isolated PostgreSQL database, and all 24 passed (see [Stage 1](#job-1--m2-integration-validation)).

CI runs the same test suite (`mvn test`, without `clean`) — [`.github/workflows/backend-ci.yml`](.github/workflows/backend-ci.yml) on pushes and pull requests that touch `backend/`. It passed on the integration branch at commit `adaa149` ([run 52492600022](https://github.com/the-illuminatus/Spring_backend_based_NLP-AI/actions/runs/52492600022)), and again after the merge into M2 at commit `adcbe82` ([run 52906407192](https://github.com/the-illuminatus/Spring_backend_based_NLP-AI/actions/runs/52906407192)). The counts above come from the local run, not from the CI log.

### Automated tests

Run against **H2**, **Mockito mocks** of `KafkaTemplate` / `RabbitTemplate` / AMQP `Channel`, and Spring's `ApplicationContextRunner` — **no real broker, no Docker, no Gemini call**.

| Area | Coverage |
|---|---|
| QueryJob state machine | legal / illegal transitions enforced by the entity |
| Async API | `202` + `Location` + body · `400` blank · `401` unauthenticated (POST + GET) · `200` GET · `404` unknown / not-owned |
| Security / ownership | one user cannot read another user's job; safe error messages; no leak of provider/DB detail |
| V1 regression | `POST /api/v1/query/generate` still returns the V1 contract and still requires auth |
| RabbitMQ dispatcher | publishes `QueryCommand` to `query.process`; publish failure → job `FAILED` |
| RabbitMQ consumer | ack after success; nack + requeue on first infra failure; nack (no requeue) + mark `FAILED` on redelivery; no authentication left on the listener thread |
| Worker ownership (M0) | a job processed on a thread with no `SecurityContext` completes and records history for its owner; V1 still uses the request's `SecurityContext` |
| Delivery semantics (M0, H2) | two concurrent workers → pipeline runs once; duplicate of a finished job acked and ignored; duplicate while the job is `RUNNING` → job unaffected (JOB-1); job left `RUNNING` by a crash → rechecked, then `FAILED` + dead-lettered, never re-run |
| Switch wiring (M0) | every combination of the RabbitMQ and Kafka switches wires exactly one dispatcher and one emitter; listener prefetch / concurrency and Kafka `max.block.ms` reach the real client objects |
| Kafka publisher | each event type serialized to JSON, sent to `query.events`, keyed by `jobId` |
| Kafka consumer | consumes events, projects latest-per-job, ignores unparseable payloads |
| Broker-disabled config | full context loads with no `ConnectionFactory` / `KafkaTemplate` / `ProducerFactory`; in-process + no-op beans only |
| In-process E2E | `@SpringBootTest`: submit → `PENDING` → `RUNNING` → `COMPLETED` / `FAILED` (with a mocked `QueryService`) |

### Live smoke test

A separate manual run against **real local PostgreSQL + RabbitMQ + Kafka** (see *Live Verification* below). The automated broker tests use mocks and are **not** a live-broker integration test.

### JOB-1 + M2 integration validation

Branch `integration/job1-m2-boot421` combines the JOB-1 duplicate-delivery fix with the M2 migration to Spring Boot 4.2.1. The project owner accepted its validation on 2026-12-29. It was merged into the M2 branch (`feature/phase3-m2-platform-migration`) on 2026-12-31 through [PR #24](https://github.com/the-illuminatus/Spring_backend_based_NLP-AI/pull/24), merge commit `adcbe82`. M2 is **not merged into `main`, not deployed and not production-ready**.

| Step | Status |
|---|---|
| Local integration validation | Passed |
| GitHub CI on the integration branch (`backend-ci`, `mvn test`) | Passed at commit `adaa149` ([run 52492600022](https://github.com/the-illuminatus/Spring_backend_based_NLP-AI/actions/runs/52492600022)) |
| Merge into M2 | Done on 2026-12-31 ([PR #24](https://github.com/the-illuminatus/Spring_backend_based_NLP-AI/pull/24), `adcbe82`) |
| GitHub CI on M2 after the merge | Passed at commit `adcbe82` ([run 52906407192](https://github.com/the-illuminatus/Spring_backend_based_NLP-AI/actions/runs/52906407192)) |
| Merge into `main` | Not approved |
| Production deployment | Not approved |

CI did not perform any of the runs below. They were local runs on commit `ac45f38`, with isolated databases and brokers and a stub in place of the AI model. Stages 2A and 2B used the packaged JAR, running as two application instances.

| Stage | Result |
|---|---|
| **1. PostgreSQL 17.10** | All 24 PostgreSQL contract tests and all 46 JOB-1 job tests passed. In 15,000 rounds of competing workers, no job was finalised twice. |
| **2A. RabbitMQ 3.13.7** | Duplicates, competing instances, broker restart and kill, and dead-lettering passed. The first run stopped at 60 of 61 checks because a timing check on crash recovery was too strict. That scenario was rerun in full with a corrected check: 14 of 14. A follow-up check showed that a restarted instance processes jobs itself: 11 of 11. |
| **2B. Kafka 3.8.0, with RabbitMQ** | 106 of 106 checks passed. 175 jobs produced 525 events, with no event lost or duplicated. JOB-1 crash recovery with Kafka on took 600.4 s and 40 rechecks, as configured. |

Details, limits and evidence locations: [`docs/architecture/phase-3-m2.md`](docs/architecture/phase-3-m2.md#job-1--m2-integration-validation).

---

## Live Verification

A real local smoke test was run during Phase 2 with `QUERYPILOT_MESSAGING_ENABLED=true` against running PostgreSQL, RabbitMQ, and Kafka. Phase 3 / M0 manual results (in-process `COMPLETED` with owner-scoped history; Kafka-unavailable timings; RabbitMQ scenarios outstanding at that time) are recorded in [`docs/architecture/phase-3-m0.md`](docs/architecture/phase-3-m0.md). The later runs with real brokers are described in [JOB-1 + M2 integration validation](#job-1--m2-integration-validation).

**Verified live:**

- PostgreSQL reachable; `QueryJob` rows persisted with timestamps.
- `POST /api/v1/queries` → `202` with `jobId` and `Location` header.
- RabbitMQ `query.process`: message **published → consumed → acknowledged**; `messages_ready = 0`, `messages_unacknowledged = 0`; `query.process.dlq` **empty**; one consumer running.
- Kafka `query.events`: three records, **all keyed by `jobId`**, in order — `QUERY_REQUESTED` → `QUERY_STARTED` → `QUERY_FAILED`. Payloads contained only `{ eventType, jobId, timestamp }` plus a safe `errorMessage`; **no credentials, no SQL, no stack traces, no result rows**.
- `QueryJob` transitions observed live: `PENDING` → `RUNNING` → `FAILED`.
- V1: `POST /api/v1/query/generate` responded **synchronously** (no `jobId`, no `Location`), with the standard envelope and a safe message — confirming V1 is **not** routed through the async path.

**Limitation — the Gemini `COMPLETED` path was NOT live-verified.** The smoke-test environment had no working `GEMINI_API_KEY` / outbound Gemini access, so the live job ended in `FAILED`. The failure was handled correctly and safely at every layer (safe messages, correct HTTP status, correct job state, correct events, correct RabbitMQ ack). The end-to-end `Gemini → SQLValidator → PostgreSQL → COMPLETED` result is covered by **automated tests only** (with a mocked `QueryService`) and has not been observed against a real Gemini call in this run.

---

## Security

1. **JWT** protects every endpoint except `/auth/**` and Swagger; passwords are BCrypt-hashed.
2. **`QueryJob` reads are owner-scoped** — the owner email comes from the JWT `SecurityContext`; a non-owner gets `404`.
3. **LLM output always passes `SQLValidator`** before execution — a single read-only `SELECT` or it is rejected.
4. **`QueryExecutionService` performs the database execution** — via `DatabaseClient` / `PostgresDatabaseClient` (`JdbcTemplate`).
5. **Async code does not use LLM/database classes directly** — dispatchers, the RabbitMQ consumer, and `QueryJobProcessor` call `QueryService` only; there is no `LLM → PostgreSQL` shortcut.
6. **Broker payloads carry metadata only:**

   ```text
   RabbitMQ  QueryCommand { jobId, question }
   Kafka     QueryEvent   { eventType, jobId, timestamp, rowCount?, errorMessage? }
   ```

   No API keys, no database credentials, no stack traces, no raw SQL, no full query result sets. Completed results live only in `query_job.result_json` and are returned only via the authenticated, owner-scoped `GET`.

---

## Engineering Design Decisions

- **V1 stays stable.** The synchronous endpoint and its pipeline classes are untouched; a regression test guards the contract.
- **Phase 2 is additive.** New packages, new endpoints, new config — nothing V1 depends on changed.
- **Two brokers, two clear jobs.** RabbitMQ for work dispatch (a worker acts, acks, retries, dead-letters); Kafka for lifecycle events (consumers observe, replayable, keyed by `jobId`).
- **One processing core.** Both the in-process executor and the RabbitMQ consumer call the same `QueryJobProcessor`, which calls the same `QueryService`. The NL2SQL logic exists once.
- **`SQLValidator` is mandatory** on every path.
- **Messaging is fully optional.** With the messaging flag off and the Kafka flag unset, no broker code loads and no connection is attempted — V1 runs on PostgreSQL alone.
- **Local-first.** KRaft Kafka (no ZooKeeper), single-node everything, Docker Compose. Scope deliberately excludes distributed-systems machinery (outbox, exactly-once, Schema Registry, Streams, microservices) that a single-service portfolio project does not need.

---

## Current Limitations

- Single Spring Boot service; single-node local Kafka; one Kafka partition.
- Kafka publication is **best-effort** — a failed send logs and drops the event (no transactional outbox).
- Kafka events of one job can be stored **out of order**: `QUERY_REQUESTED` may come after `QUERY_STARTED` or `QUERY_COMPLETED`, because different application instances publish them. Kafka preserves record order within a partition, but independent producers do not have a coordinated global ordering guarantee. Events from different application instances can therefore arrive at the broker in an order different from their logical lifecycle order. Consumers must not assume lifecycle order.
- RabbitMQ retry is a **single redelivery**; the DLQ is **passive** (no automatic reprocessing or alerting). A job left `RUNNING` by a crashed worker is marked `FAILED` after the recheck period (about 10 minutes), not resumed.
- If a worker dies **and** the queue `query.process.recheck` is unavailable, the message goes to the DLQ but the job can stay `RUNNING` indefinitely. There is no automatic recovery for this yet.
- A **database outage** while a job is claimed or its result is saved can have the same effect, even if the original worker is still alive: the message goes to the DLQ and the job stays `RUNNING`. Found by reading the code, not tested. See [E1](docs/architecture/phase-3-m2.md#risks-recorded-after-the-merge).
- **Do not run application versions with and without the JOB-1 fix on the same RabbitMQ queue.** Stop all old instances before starting new ones, and do the same in a rollback. See [E2](docs/architecture/phase-3-m2.md#risks-recorded-after-the-merge).
- No RabbitMQ publisher confirms — a publish lost after the job is saved leaves the job `PENDING`.
- In-process jobs are not recovered after a restart (a recovery sweeper is planned for Phase 3 / M6).
- With the Kafka switch on and Kafka down, startup takes about 49 s (pre-existing topic-creation timeout).
- `QueryJob` results are stored locally as JSON with no size cap or retention policy.
- No SSE / live-streaming endpoint — clients poll.
- The lifecycle projection is in-memory (bounded, LRU) and is lost on restart; it has no read endpoint.
- The live `COMPLETED` path over **RabbitMQ** was verified with a real broker and a stub model, not with a real Gemini call; the in-process `COMPLETED` path was verified live in Phase 3 / M0 (see [`docs/architecture/phase-3-m0.md`](docs/architecture/phase-3-m0.md)).

Most of these are scoping choices for a local, single-service demo. The ones about event order and jobs left `RUNNING` are recorded follow-ups, and the one about mixed versions is an operational restriction.

### Not production-ready

Accepting the JOB-1 + M2 integration does not make the application ready for production. Still open:

- **SEC-1** — generated SQL has no dedicated read-only database identity. It runs with the application's own database user.
- **SEC-2** — generated SQL has no execution timeout, row limit or read-only transaction.
- **Schemas** — Spring Boot 4.2.1 / Hibernate 7 has not been checked against the real development and production schemas.
- **Other follow-ups** — listed under *Production readiness* in [`docs/architecture/phase-3-m2.md`](docs/architecture/phase-3-m2.md#production-readiness).

---

## Future Roadmap

**None of the following is implemented.**

- SSE / live query-status streaming (`GET /api/v1/queries/{id}/stream`).
- Stronger delivery guarantees — transactional outbox / publisher confirms.
- A persistent lifecycle projection with its own read API.
- Richer observability (metrics, dashboards, DLQ alerting).
- An optional local LLM provider alongside Gemini.

---

## Repository Structure

```text
Spring_backend_based_NLP-AI/
├── backend/                         Spring Boot 3.2.4 application
│   ├── pom.xml
│   └── src/
│       ├── main/java/com/querypilot/
│       │   ├── controller/          AuthController, QueryController (V1),
│       │   │                        QueryJobController (V2), Metadata/Prompt/History/SavedQuery
│       │   ├── service/ (+impl/)     QueryService (NL2SQL core), Auth, Metadata, Prompt, History, ...
│       │   ├── query/job/            Phase 2: QueryJob, state machine, dispatchers,
│       │   │                        QueryJobProcessor, RabbitMQ config + consumer,
│       │   │                        Kafka config + emitter + QueryLifecycleListener
│       │   ├── client/              LLMClient/GeminiClient, DatabaseClient/PostgresDatabaseClient, MetadataClient
│       │   ├── validator/           SQLValidator / DefaultSQLValidator
│       │   ├── config/              JWT, Gemini, OpenAPI, MessagingProperties, KafkaEventsCondition
│       │   ├── dto/ · entity/ · repository/ · security/ · exception/ · export/ · prompt/
│       └── test/java/com/querypilot/  219 tests (JUnit 5, Mockito, H2, ApplicationContextRunner)
├── frontend/                        Angular 19 + Angular Material client
├── docker/
│   └── docker-compose.yml           postgres · rabbitmq · kafka (KRaft) + kafka-ui behind the kafka profile
├── docs/
│   └── architecture/
│       ├── phase-2.md               detailed Phase 2 design notes
│       ├── phase-3-m0.md            Phase 3 M0 stabilisation — changes, evidence, open checks
│       └── phase-3-m2.md            Phase 3 M2 migration to Boot 4.2.1 and JOB-1 integration — evidence, open gates
├── .github/workflows/
│   └── backend-ci.yml               backend build + tests
└── README.md
```

---

## Current Status

**V1** — stable synchronous NL2SQL application (Java 21, Spring Boot 3.2.4, Angular 19, PostgreSQL, JWT, Gemini, metadata-grounded generation, SQL validation, read-only execution, history, saved queries, export, metadata APIs).

**Phase 2** — implemented asynchronous / event-driven enhancement: `QueryJob` + state machine, async API with an in-process fallback, RabbitMQ work dispatch with manual ack / redelivery / DLQ, Kafka lifecycle events with one consumer, a local Docker Compose stack, and a messaging feature flag.

**Phase 3 / M0 (branch `feature/phase3-m0-stabilisation`)** — stabilisation of the Phase 2 path: explicit job-owner propagation (fixes `FAILED` RabbitMQ jobs), atomic job claim and duplicate-delivery handling, a separate Kafka switch, bounded Kafka blocking, RabbitMQ prefetch/concurrency limits, Kafka behind a Compose profile, and backend CI. 78 automated tests pass; in-process `COMPLETED` verified live; RabbitMQ / Kafka scenarios and Compose validation are outstanding (Docker not available) — see [`docs/architecture/phase-3-m0.md`](docs/architecture/phase-3-m0.md).

**Phase 3 / M2 with the JOB-1 fix (branch `feature/phase3-m2-platform-migration`)** — the JOB-1 duplicate-delivery fix together with the migration to Spring Boot 4.2.1. Validation accepted on 2026-12-29: 195 tests passed, 0 failed, 24 skipped, plus local runs with real PostgreSQL, RabbitMQ and Kafka (see [validation](#job-1--m2-integration-validation)). Merged into M2 on 2026-12-31 ([PR #24](https://github.com/the-illuminatus/Spring_backend_based_NLP-AI/pull/24)). Not merged into `main`, not deployed, not production-ready.

**Phase 2 verification** — 47 automated tests passing; a real local PostgreSQL + RabbitMQ + Kafka smoke test completed (RabbitMQ publish → consume → ack verified; Kafka lifecycle events verified; V1 verified independently; async API verified; `PENDING → RUNNING → FAILED` observed live). A live successful Gemini generation was **not** verified in this environment (no Gemini key) — the `COMPLETED` path is covered by automated tests.

**Branches**

- `main` — stable V1 baseline.
- `feature/phase2-event-driven-nl2sql` — Phase 2 implementation. **Not merged into `main`.**
- `feature/phase3-m0-stabilisation` — Phase 3 M0 stabilisation, branched from the Phase 2 branch. Included in M2. **Not merged into `main`.**
- `feature/phase3-m2-platform-migration` — M2 migration (Spring Boot 4.2.1), including the JOB-1 fix since 2026-12-31. **Not merged into `main`.**
- `integration/job1-m2-boot421` — used to combine and validate the JOB-1 fix with M2. Merged into M2 on 2026-12-31 ([PR #24](https://github.com/the-illuminatus/Spring_backend_based_NLP-AI/pull/24)).

---

## License

Distributed under the MIT License.
