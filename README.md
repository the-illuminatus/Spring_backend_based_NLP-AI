# QueryPilot

**Ask a PostgreSQL database questions in plain English. QueryPilot generates the SQL, validates it, runs it and returns the result.**

![Java](https://img.shields.io/badge/Java-21-orange)
![Spring Boot](https://img.shields.io/badge/Spring%20Boot-3.2.4-brightgreen)
![Angular](https://img.shields.io/badge/Angular-19-red)
![Messaging](https://img.shields.io/badge/RabbitMQ%20%2B%20Kafka-optional-blue)
![License](https://img.shields.io/badge/License-MIT-blue)

QueryPilot is a full-stack natural-language-to-SQL (NL2SQL) application. A Spring Boot backend builds a prompt from live PostgreSQL metadata, Google Gemini proposes a SQL statement, and a validator checks that statement before anything is executed. An Angular client provides login, a query console, history, saved queries and export.

The backend can process a question in two ways:

- **V1, synchronous:** one HTTP request runs the whole pipeline and returns the result. This is what the Angular client uses.
- **V2, asynchronous (Phase 2):** the API accepts a job and returns immediately, and the caller polls for the result. Jobs run in-process by default, or through RabbitMQ when messaging is enabled. Kafka lifecycle events are optional and have their own switch.

V1 and V2 are names for the two processing paths, not URL versions. Both are served under `/api/v1`, and both run the same NL2SQL pipeline.

---

## Table of Contents

- [Why QueryPilot?](#why-querypilot)
- [Screenshots](#screenshots)
- [Features](#features)
- [Architecture](#architecture)
- [V1: Synchronous Query Flow](#v1-synchronous-query-flow)
- [V2: Asynchronous Query Jobs](#v2-asynchronous-query-jobs)
- [Messaging: RabbitMQ and Kafka](#messaging-rabbitmq-and-kafka)
- [Security](#security)
- [API Reference](#api-reference)
- [Data and Persistence](#data-and-persistence)
- [Technology Stack](#technology-stack)
- [Setup Guide](#setup-guide)
- [Configuration](#configuration)
- [Testing and Verification](#testing-and-verification)
- [Design Decisions](#design-decisions)
- [Known Limitations](#known-limitations)
- [Repository Structure](#repository-structure)
- [Project Status and Roadmap](#project-status-and-roadmap)
- [Documentation](#documentation)
- [Contributing](#contributing)
- [License](#license)

---

## Why QueryPilot?

- **Grounded in the real schema.** The prompt is built from metadata read from the connected database, not from a hand-written schema description.
- **The model's output is not trusted.** Generated SQL is only a candidate until it passes validation. No code path sends it straight to the database.
- **One pipeline, two ways to run it.** Synchronous requests and asynchronous jobs share the same service, so the NL2SQL logic exists once.
- **Runs without brokers.** PostgreSQL is the only required infrastructure. RabbitMQ and Kafka are optional, and each has its own switch.
- **Replaceable integrations.** The LLM and database sit behind `LLMClient` and `DatabaseClient` interfaces.
- **Usable end to end.** The Angular client covers the full V1 workflow, from registration to export.

---

## Screenshots

### Query Generation

<img width="1918" height="965" alt="NL2SQL_query_generation" src="https://github.com/user-attachments/assets/0f49a49c-969b-40d7-8947-0ad2cd9ce4de" />

### Results

<img width="1917" height="857" alt="NL2SQL_results" src="https://github.com/user-attachments/assets/b4d45db4-b01e-494d-bf53-07ddcce944fc" />

### Dashboard

<img width="1918" height="962" alt="NL2SQL_dashboard" src="https://github.com/user-attachments/assets/dff8676a-be56-4be1-aedc-4b2b0ca4a061" />

<details>
<summary><strong>More screenshots: login, history, saved queries, profile</strong></summary>

### Login

<img width="1918" height="962" alt="NL2SQL_login" src="https://github.com/user-attachments/assets/dc611a18-534c-45f2-b869-6a4ae17aaac1" />

### History

<img width="1918" height="960" alt="NL2SQL_history" src="https://github.com/user-attachments/assets/1b72bafe-c59c-4b26-88c3-ae3d23bedb55" />

### Saved Queries

<img width="1918" height="966" alt="NL2SQL_Saved_Queries" src="https://github.com/user-attachments/assets/6dcc3557-159b-4b89-a2df-e5c17c3ff1b7" />

### Profile

<img width="1918" height="966" alt="NL2SQL_profile" src="https://github.com/user-attachments/assets/a44d8831-9838-4907-a281-b2d787759b2d" />

</details>

---

## Features

| Area | What is implemented |
|---|---|
| **NL2SQL pipeline** | Live metadata discovery (schemas, tables, views, columns, keys), prompt construction, SQL generation with Google Gemini, SQL validation, execution with typed results |
| **Query tools** | Per-user query history, saved queries (save, rename, delete), CSV and Excel export |
| **Asynchronous jobs** | `QueryJob` entity with an enforced state machine, submit and poll endpoints, bounded in-process executor |
| **Messaging (optional)** | RabbitMQ work queue with atomic job claiming, manual acknowledgement and a dead-letter queue; Kafka lifecycle events with one consumer |
| **Security** | Stateless JWT authentication, BCrypt password hashing, owner-scoped jobs, history and saved queries |
| **API** | Uniform `ApiResponse<T>` envelope for JSON responses, central error handling, OpenAPI with Swagger UI |
| **Frontend** | Angular 19 and Angular Material client, route guard, JWT interceptor |

### Frontend

The Angular client uses the V1 endpoints. It does not call the asynchronous job API yet.

- **Login and Register:** account access.
- **Dashboard:** landing page after login, with links to the main tasks.
- **Query console:** ask a question, view the SQL and results, save the query or export the results.
- **History:** past successful queries, with a detail dialog.
- **Saved Queries:** list, detail and rename dialogs.
- **Profile:** details of the logged-in user.

`auth.interceptor.ts` attaches the JWT to API requests, and `auth.guard.ts` protects the authenticated routes.

---

## Architecture

```mermaid
flowchart TB
    UI["Angular 19 client"]
    EXT["API client<br/>Swagger UI, curl, scripts"]

    subgraph API["Spring Boot REST API, secured with JWT"]
        QC["QueryController<br/>POST /api/v1/query/generate"]
        QJC["QueryJobController<br/>POST /api/v1/queries<br/>GET /api/v1/queries/{id}"]
    end

    subgraph ASYNC["V2 job processing"]
        JOB["QueryJobService"]
        INP["In-process executor<br/>messaging disabled, default"]
        RMQ["RabbitMQ queue query.process<br/>messaging enabled"]
        PROC["QueryJobProcessor"]
    end

    CORE["QueryService<br/>shared NL2SQL pipeline"]
    GEM["Google Gemini API"]
    PG[("PostgreSQL")]
    KAFKA["Kafka topic query.events<br/>Kafka events enabled"]
    LIS["QueryLifecycleListener"]

    UI --> QC
    EXT --> QC
    EXT --> QJC
    QC --> CORE
    QJC --> JOB
    JOB --> INP --> PROC
    JOB --> RMQ --> PROC
    PROC --> CORE
    CORE --> GEM
    CORE --> PG
    JOB -->|job state| PG
    PROC -->|job state| PG
    JOB -.->|lifecycle events| KAFKA
    PROC -.->|lifecycle events| KAFKA
    KAFKA -.-> LIS
```

Only one of the two job transports is active at a time. `querypilot.messaging.enabled` decides which:

| | `false` (default) | `true` |
|---|---|---|
| V1 endpoint | Works | Works, unchanged |
| V2 endpoints | Work, using a bounded in-process executor | Work, using RabbitMQ |
| Required infrastructure | PostgreSQL | PostgreSQL and RabbitMQ |
| RabbitMQ connection | None: the RabbitMQ auto-configuration is not loaded | Yes |

Kafka lifecycle events have a separate switch, `querypilot.events.kafka.enabled`, added in Phase 3 M0. If it is not set, it follows `querypilot.messaging.enabled`:

| `messaging.enabled` | `events.kafka.enabled` | Jobs run through | Lifecycle events | Infrastructure |
|---|---|---|---|---|
| `false` (default) | not set | In-process executor | Not published | PostgreSQL |
| `true` | not set | RabbitMQ | Kafka | PostgreSQL, RabbitMQ and Kafka |
| `true` | `false` | RabbitMQ | Not published | PostgreSQL and RabbitMQ |
| `false` | `true` | In-process executor | Kafka | PostgreSQL and Kafka |

When Kafka events are off, the Kafka auto-configuration is not loaded and no connection is attempted.

---

## V1: Synchronous Query Flow

`POST /api/v1/query/generate` runs the whole pipeline inside one request.

```mermaid
flowchart TD
    Q["Question + JWT"] --> C["QueryController"]
    C --> S["QueryService"]
    S --> P["PromptService<br/>question + live database metadata"]
    P --> L["LLMClient / GeminiClient<br/>Google Gemini proposes SQL"]
    L --> V{"SQLValidator"}
    V -->|rejected| E["Error response<br/>nothing is executed"]
    V -->|accepted| X["QueryExecutionService<br/>DatabaseClient runs the SQL on PostgreSQL"]
    X --> H["QueryHistoryService<br/>saves the successful query"]
    H --> R["200 OK<br/>SQL, columns, rows, row count, execution time"]
```

1. `PromptService` reads schemas, tables, columns and keys from PostgreSQL and combines them with the question.
2. `GeminiClient` sends the prompt to Gemini and returns the proposed SQL.
3. `SQLValidator` accepts or rejects the SQL. See [Security](#sql-validation).
4. `QueryExecutionService` runs accepted SQL through `DatabaseClient`.
5. `QueryHistoryService` records the query for the logged-in user. Failed queries are not recorded.

CSV and Excel export accept a question and run this same pipeline again. Each export is therefore a new Gemini call, and its SQL can differ from the result shown earlier.

---

## V2: Asynchronous Query Jobs

`POST /api/v1/queries` stores a `QueryJob`, hands it to the active transport and returns `202 Accepted` with a job ID. The caller polls `GET /api/v1/queries/{id}` until the job is `COMPLETED` or `FAILED`. There is no streaming endpoint.

### In-process mode (default)

A bounded executor (2 to 4 threads, queue of 50) runs the job inside the application. Query history is saved for the owner stored on the job. If the queue is full, the job is marked `FAILED` with a "busy" message. Lifecycle events are published only if the Kafka switch is turned on.

### RabbitMQ mode

This sequence shows the flow with `querypilot.messaging.enabled=true` and Kafka events on:

```mermaid
sequenceDiagram
    actor C as API client
    participant API as Spring Boot API
    participant PG as PostgreSQL
    participant MQ as RabbitMQ
    participant W as Job worker
    participant QS as QueryService
    participant K as Kafka

    C->>API: POST /api/v1/queries
    API->>PG: save job as PENDING
    API-)K: QUERY_REQUESTED
    API->>MQ: QueryCommand (jobId, question)
    API-->>C: 202 Accepted, jobId, Location

    MQ->>W: deliver QueryCommand
    W->>PG: claim job, PENDING to RUNNING
    W-)K: QUERY_STARTED
    W->>QS: run the shared pipeline for the job's owner
    QS-->>W: result or error
    alt success
        W->>PG: job COMPLETED, result stored as JSON
        W-)K: QUERY_COMPLETED
    else failure
        W->>PG: job FAILED, safe message
        W-)K: QUERY_FAILED
    end
    W-->>MQ: acknowledge

    C->>API: GET /api/v1/queries/{id}
    API->>PG: load job owned by this user
    API-->>C: status, and result or error
```

The worker thread has no logged-in user, so the worker reads the owner from the stored job and passes it to `QueryService` explicitly. Phase 3 M0 added this; see [History owner in RabbitMQ mode](#history-owner-in-rabbitmq-mode) for what has been verified.

### QueryJob lifecycle

```mermaid
stateDiagram-v2
    [*] --> PENDING: job submitted
    PENDING --> RUNNING: worker claims the job
    PENDING --> FAILED: could not be dispatched
    RUNNING --> COMPLETED: result stored
    RUNNING --> FAILED: generation, validation or execution error
    COMPLETED --> [*]
    FAILED --> [*]
```

- **Claiming is atomic.** A worker starts a job with one conditional database update that succeeds only while the job is `PENDING`. If several workers receive the same job, only one runs the query.
- **The entity enforces the final transitions.** They go through `markCompleted()` and `markFailed()`, which reject a transition that is not allowed. There is no public status setter.
- **Public ID:** a UUID. The numeric primary key stays internal.
- **Ownership:** the owner is taken from the authenticated user at submission. Another user's job returns `404`, the same as an unknown ID.
- **Results and errors:** a completed job stores its result as JSON. A failed job stores a safe message, never a raw provider or database error.
- **Transactions:** each state change uses its own short transaction, so none stays open during the Gemini call.

---

## Messaging: RabbitMQ and Kafka

The two brokers have different jobs. RabbitMQ says "do this work"; Kafka says "this happened".

| | RabbitMQ | Kafka |
|---|---|---|
| Role | Work dispatch | Lifecycle events |
| Destination | Queue `query.process` | Topic `query.events` (1 partition) |
| Payload | `QueryCommand { jobId, question }` | `QueryEvent { eventType, jobId, timestamp, rowCount?, errorMessage? }` |
| Identifier | `correlationId` = job ID | Message key = job ID |
| Consumer | Runs the query and updates the job | Logs the event and keeps the latest one per job in memory |
| Changes job state? | Yes | Never |
| On failure | One redelivery, then the dead-letter queue | Logged and dropped (best effort) |

### RabbitMQ: work dispatch

```mermaid
flowchart LR
    D["RabbitQueryJobDispatcher"] -->|QueryCommand as JSON| Q["query.process"]
    Q --> C["QueryJobRabbitConsumer<br/>manual acknowledgement"]
    C --> P["QueryJobProcessor"]
    C -->|unexpected failure, first delivery: requeue| Q
    Q -->|unexpected failure, redelivery: dead-letter| DLQ["query.process.dlq<br/>no consumer"]
```

- **The message is acknowledged after the final job state is saved.**
- **Query failures are not retried.** An LLM, validation or execution error marks the job `FAILED` and acknowledges the message, because repeating the same work is unlikely to help.
- **Infrastructure failures get one redelivery.** If the job's state cannot be saved, the message is requeued once. If that also fails, the job is marked `FAILED` where possible and the message goes to `query.process.dlq`.
- **The redelivery does not always repeat the work.** If the first attempt had already claimed the job, it cannot be claimed again and the job ends `FAILED`. This also happens if the first worker is still running the query; see [Jobs and messaging](#jobs-and-messaging).
- **Duplicates of finished jobs are ignored.** The message is acknowledged, and nothing is run again.
- **Each consumer takes one message at a time.** One or two consumers run per application instance by default.

### Kafka: lifecycle events

- **Events:** `QUERY_REQUESTED`, `QUERY_STARTED`, `QUERY_COMPLETED` (with the row count) and `QUERY_FAILED` (with the safe message).
- **Consumer:** `QueryLifecycleListener` keeps the latest event for up to 1,000 jobs in memory. It never runs SQL, calls Gemini or changes a job.
- **If Kafka is unavailable:** each publish can block its caller for up to 5 seconds (`max.block.ms`). The failure is then logged and the event is lost.
- **Local broker:** a single Kafka node in KRaft mode, without ZooKeeper.

---

## Security

### SQL validation

```mermaid
flowchart LR
    LLM["Gemini output<br/>untrusted candidate"] --> VAL{"SQLValidator"}
    VAL -->|rejected| ERR["InvalidSqlException"]
    VAL -->|accepted| EXE["QueryExecutionService"] --> PG[("PostgreSQL")]
```

Both V1 and V2 go through this check. `DefaultSQLValidator` requires that:

- the first keyword is `SELECT`
- there is only one statement
- there are no SQL comments
- none of these keywords appear: `INSERT`, `UPDATE`, `DELETE`, `DROP`, `ALTER`, `TRUNCATE`, `CREATE`, `MERGE`, `CALL`, `EXEC`, `GRANT`, `REVOKE`

**What this does not guarantee.** The validator checks keywords and the overall shape of the statement; it is not a SQL parser. PostgreSQL does not enforce read-only access here: accepted SQL runs on the application's normal connection, not in a read-only transaction or under a restricted role. The validator also does not control which tables are read. Use QueryPilot only with a database whose full contents its users are allowed to see.

### Application security

- **Authentication:** every endpoint except `/api/v1/auth/**` and the API documentation requires a JWT. Sessions are stateless.
- **Passwords:** stored as BCrypt hashes.
- **Ownership:** jobs, history entries and saved queries can only be read by the user who owns them.
- **Error messages:** provider and database errors are logged on the server, and callers get a safe message.
- **Broker payloads:** RabbitMQ messages contain the job ID and the user's question. Kafka events contain job metadata only. Neither carries generated SQL, result rows or credentials.
- **Secrets:** supplied through environment variables. The `dev` profile has an insecure fallback JWT secret for local use only, and the Compose file uses default local passwords.

---

## API Reference

With the backend running:

- Swagger UI: `http://localhost:8080/swagger-ui/index.html`
- OpenAPI document: `http://localhost:8080/v3/api-docs`

To call a protected endpoint from Swagger UI, log in through `/api/v1/auth/login`, select **Authorize** and paste the token.

All paths below start with `/api/v1`.

| Endpoint | Purpose |
|---|---|
| `POST /auth/register` | Create an account |
| `POST /auth/login` | Get a JWT |
| **`POST /query/generate`** | **V1:** generate, validate and run a query, and return the result |
| `POST /query/export/csv`, `POST /query/export/excel` | Run a question and download the result |
| **`POST /queries`** | **V2:** submit a job |
| **`GET /queries/{id}`** | **V2:** get a job's status, result or error |
| `GET /history`, `GET /history/{id}`, `DELETE /history/{id}` | Query history |
| `POST /saved-queries`, `GET /saved-queries` | Save a query, list saved queries |
| `GET`, `PUT`, `DELETE /saved-queries/{id}` | Read, rename or delete a saved query |
| `GET /metadata/schemas`, `GET /metadata/schemas/{schema}` | Browse schemas |
| `GET /metadata/tables/{schema}/{table}` | Table details |
| `GET /metadata/health` | Metadata connection check |
| `POST /prompt/build` | Show the prompt for a question without calling Gemini |

### Asynchronous job example

```http
POST /api/v1/queries
Authorization: Bearer <token>
Content-Type: application/json

{ "question": "How many users registered this month?" }
```

The response is `202 Accepted` with a `Location` header. Its `data` contains `jobId`, `status`, `createdAt` and `statusUrl`.

| Job status | `GET /api/v1/queries/{id}` also returns |
|---|---|
| `PENDING`, `RUNNING` | The question and timestamps |
| `COMPLETED` | `result`, in the same shape as the V1 result |
| `FAILED` | `errorMessage` |

---

## Data and Persistence

PostgreSQL stores the application's own data and is also the database that questions are run against.

| Entity | Table | Contents |
|---|---|---|
| `User` | `users` | Accounts and BCrypt password hashes |
| `QueryHistory` | `query_history` | Successful queries per user, from V1 requests and asynchronous jobs |
| `SavedQuery` | `saved_queries` | Queries the user chose to keep |
| `QueryJob` | `query_job` | Asynchronous jobs: owner, status, result, error and timestamps |

In the `dev` profile, Hibernate creates and updates the tables (`ddl-auto: update`). The `prod` profile only validates the schema, and the project has no migration scripts yet, so the tables must exist before startup. That includes `query_job`, which Phase 2 adds.

---

## Technology Stack

| Area | Technology |
|---|---|
| Backend | Java 21, Spring Boot 3.2.4, Spring Security, Spring Data JPA, Maven |
| Frontend | Angular 19, Angular Material, TypeScript, RxJS |
| AI | Google Gemini |
| Database | PostgreSQL, with H2 for automated tests |
| Messaging (optional) | RabbitMQ with Spring AMQP, Apache Kafka with Spring for Apache Kafka |
| Authentication | JWT (HS256), BCrypt |
| API documentation | springdoc-openapi with Swagger UI |
| Export | Apache POI for Excel |
| Local infrastructure | Docker Compose |

---

## Setup Guide

### Prerequisites

- Java 21 and Maven
- Node.js 20.11.1 or newer in the 20.x line, or 22+
- PostgreSQL, installed locally or started with Docker
- A Google Gemini API key
- Docker with Compose, only if you want the provided PostgreSQL, RabbitMQ and Kafka containers

The commands below use Bash. On Windows, use Git Bash or set the variables in PowerShell with `$env:NAME = "value"`.

### 1. Clone the repository

```bash
git clone https://github.com/the-illuminatus/Spring_backend_based_NLP-AI.git
cd Spring_backend_based_NLP-AI
```

### 2. Prepare PostgreSQL

Use **one** of these options.

**Existing PostgreSQL server:**

```sql
CREATE DATABASE querypilot;
```

**Docker:** this creates the `querypilot` database, with user and password `postgres`. Port 5432 must be free.

```bash
docker compose -f docker/docker-compose.yml up -d postgres
```

### 3. Set the environment variables

```bash
export SPRING_DATASOURCE_PASSWORD=your_postgres_password
export JWT_SECRET=your_own_secret_of_at_least_32_characters
export GEMINI_API_KEY=your_gemini_api_key
```

The full list is under [Configuration](#configuration).

### 4. Run the backend

```bash
cd backend
mvn spring-boot:run
```

The API starts on `http://localhost:8080`.

### 5. Run the frontend

In a second terminal, from the repository root:

```bash
cd frontend
npm install
npm start
```

The client starts on `http://localhost:4200` and forwards `/api` requests to the backend.

### 6. Use the application

Open `http://localhost:4200`, register an account and ask a question.

### Optional: enable RabbitMQ and Kafka

Kafka and Kafka UI are in the Compose profile `kafka`, so they start only with `--profile kafka`. From the repository root:

```bash
docker compose -f docker/docker-compose.yml --profile kafka up -d

export QUERYPILOT_MESSAGING_ENABLED=true
export SPRING_DATASOURCE_PASSWORD=postgres   # if you use the Compose database
cd backend
mvn spring-boot:run
```

`JWT_SECRET` and `GEMINI_API_KEY` must also be set in this terminal.

**RabbitMQ without Kafka:** leave out `--profile kafka`, and also set `QUERYPILOT_EVENTS_KAFKA_ENABLED=false`. Otherwise the application still tries to publish events to Kafka.

To stop all containers, including Kafka:

```bash
docker compose -f docker/docker-compose.yml --profile kafka down
```

| Service | Address | Notes |
|---|---|---|
| PostgreSQL 16 | `localhost:5432` | Data kept in a named volume |
| RabbitMQ 3.13 | `localhost:5672` | Management UI: `http://localhost:15672` (`guest` / `guest`) |
| Kafka 3.8 | `localhost:9092` | Single node; profile `kafka` |
| Kafka UI | `http://localhost:8085` | Optional, for viewing `query.events`; profile `kafka` |

---

## Configuration

| Variable | Default | Purpose |
|---|---|---|
| `SPRING_PROFILES_ACTIVE` | `dev` | `dev` or `prod` |
| `SERVER_PORT` | `8080` | HTTP port |
| `SPRING_DATASOURCE_PASSWORD` | None, **required** | Database password |
| `SPRING_DATASOURCE_URL` | `jdbc:postgresql://localhost:5432/querypilot` | Database URL (no default in `prod`) |
| `SPRING_DATASOURCE_USERNAME` | `postgres` | Database user (no default in `prod`) |
| `GEMINI_API_KEY` | Placeholder in `dev` | The application starts without a real key in `dev`, but queries need one |
| `GEMINI_MODEL` | `gemini-flash-latest` | Gemini model |
| `GEMINI_TIMEOUT` | `15000` | Gemini timeout in milliseconds |
| `JWT_SECRET` | Insecure fallback in `dev` | Signing secret, at least 32 bytes. Always set your own outside local development |
| `JWT_EXPIRATION` | `900000` | Token lifetime in milliseconds (15 minutes) |
| `QUERYPILOT_MESSAGING_ENABLED` | `false` | Runs asynchronous jobs through RabbitMQ |
| `QUERYPILOT_EVENTS_KAFKA_ENABLED` | Same as `QUERYPILOT_MESSAGING_ENABLED` | Publishes lifecycle events to Kafka |
| `SPRING_RABBITMQ_HOST`, `SPRING_RABBITMQ_PORT` | `localhost`, `5672` | RabbitMQ address |
| `SPRING_RABBITMQ_USERNAME`, `SPRING_RABBITMQ_PASSWORD` | `guest`, `guest` | RabbitMQ login |
| `SPRING_KAFKA_BOOTSTRAP_SERVERS` | `localhost:9092` | Kafka address |
| `SPRING_KAFKA_CONSUMER_GROUP_ID` | `querypilot-lifecycle` | Kafka consumer group |
| `SPRING_KAFKA_PRODUCER_MAX_BLOCK_MS` | `5000` | Longest time a publish may block when Kafka is unavailable, in milliseconds |

The complete list is in the [backend README](backend/README.md#configuration).

Do not commit real secrets. `.env` is ignored by Git, but the application does not load it automatically.

---

## Testing and Verification

```bash
cd backend
mvn clean test
```

The backend has **78 automated tests**: 47 from Phase 2 and 31 added in Phase 3 M0. They use H2, mocks and Spring test contexts, so they need no Docker, broker or Gemini key.

The [backend CI workflow](.github/workflows/backend-ci.yml) runs the tests on GitHub Actions for pushes and pull requests that change `backend/` or the workflow itself.

| Area | What is tested |
|---|---|
| Job state machine | Allowed and rejected transitions |
| Job API | Status codes, `Location` header, validation, authentication |
| Ownership | A user cannot read another user's job |
| V1 regression | The synchronous endpoint keeps its contract and still requires a JWT |
| RabbitMQ | Publishing, acknowledgement, requeue and dead-letter decisions, using a mocked channel |
| Kafka | Event content, message key, consumer handling of invalid payloads, using mocks |
| History owner (M0) | A job run on a thread without a logged-in user completes and saves history for its owner, using the real history service |
| Claiming and duplicates (M0) | Of two concurrent workers, only one runs the query; duplicates of finished jobs are acknowledged and ignored |
| Broker switches and limits (M0) | Each combination of the two switches, one message per consumer, the 5-second Kafka limit |
| Messaging disabled | The context loads with no broker client beans |
| In-process jobs | Submission through to `COMPLETED` or `FAILED`, with a mocked `QueryService` |

### Manual check with real brokers

During Phase 2 development, the application was also run once against local PostgreSQL, RabbitMQ and Kafka.

- **Observed:** the job was submitted, consumed from RabbitMQ and acknowledged. `QUERY_REQUESTED`, `QUERY_STARTED` and `QUERY_FAILED` arrived in Kafka in order, and the job moved from `PENDING` to `RUNNING` to `FAILED`. The V1 endpoint still answered synchronously.
- **Not observed:** a successful job. No working Gemini key was available, so the job failed at the Gemini call.

### Manual checks in Phase 3 M0

- **In-process job with real Gemini and PostgreSQL:** completed with the model `gemini-3.5-flash-lite`, and its history entry belonged to the job's owner. Five attempts with the default model, `gemini-flash-latest`, failed because the model was unavailable or timed out.
- **Kafka events on, Kafka not running:** job submission took about 5 seconds. The job still reached a final state, although it ended `FAILED` because Gemini timed out. Startup took about 49 seconds.

Details and open checks are in the [M0 record](docs/architecture/phase-3-m0.md).

### What the tests do not cover

- No automated test uses a real RabbitMQ, Kafka, PostgreSQL or Gemini instance.
- The history-owner test uses a mocked RabbitMQ channel. The owner has not been checked with a real broker.

---

## Design Decisions

- **Phase 2 adds to V1 instead of replacing it.** The synchronous endpoint stays the simplest way to use the system, and a regression test protects its contract.
- **One processing path for jobs.** The in-process executor and the RabbitMQ consumer both call `QueryJobProcessor`, which calls the same `QueryService` as V1.
- **Two brokers, because there are two needs.** A queue suits work that one worker should perform and acknowledge. A topic suits events that several consumers may want to read or replay. At this scale one broker, or none, would be enough; using both is a deliberate way to show the difference.
- **Messaging is optional.** A developer can run the whole application with PostgreSQL alone.
- **The database holds the job state.** Brokers deliver work and events, but `query_job` is the source of truth that callers poll.
- **Limited scope.** There is no transactional outbox, exactly-once processing, schema registry or split into microservices. They would add more complexity than this single service needs.

---

## Known Limitations

### History owner in RabbitMQ mode

**Status:** fixed in Phase 3 M0, but not yet verified with a real broker.

In Phase 2, saving query history read the user from Spring Security's `SecurityContext`, which a RabbitMQ listener thread does not have. A successful query job therefore ended `FAILED`. M0 reads the owner from the stored job and passes it explicitly to the history service.

**Evidence:** an integration test failed before the fix and passes with it. It uses H2 and a mocked RabbitMQ channel. Checking the saved owner with a real RabbitMQ broker is still outstanding, which is one reason M0 is not fully accepted yet. Details: [Phase 2 architecture](docs/architecture/phase-2.md#history-owner-defect-fixed-in-m0).

### SQL safety

- SQL is checked by keywords and shape, not by a parser, and the database does not enforce read-only access.
- Questions run against the application's own database, with no per-user table or row permissions.
- A valid query can be rejected if a blocked word appears in a text value, such as `'update'`.
- Generated queries have no row limit or dedicated execution timeout.

### Jobs and messaging

- A job interrupted by a crash or restart is not resumed. An in-process job may stay `PENDING` or `RUNNING`; in RabbitMQ mode, a started job can be marked `FAILED` when its message is redelivered.
- **JOB-1:** if RabbitMQ redelivers a message while the first worker is still running the query, the job is marked `FAILED`, and the first worker's later result is discarded. Its history entry may still say the query succeeded. M0 does not fix this. A fix was developed separately in [Phase 3 M2](https://github.com/the-illuminatus/Spring_backend_based_NLP-AI/tree/phase3-m2) and is not part of this version.
- RabbitMQ publisher confirms are not used. If the broker loses a message after the job is saved, the job stays `PENDING`.
- The dead-letter queue has no consumer, automatic reprocessing or alerting.
- Kafka events are best effort: a failed publish is logged and the event is lost.
- If Kafka events are on but Kafka is unavailable, each event can delay its caller by up to 5 seconds, including job submission. Startup is also slow, at about 49 seconds in one local run.
- Job results have no size limit or retention period.

### Delivery

- CI covers the backend tests only. There is no CI for the frontend and no automated deployment workflow in the repository.
- No database migrations or container image for the application itself.

---

## Repository Structure

```text
Spring_backend_based_NLP-AI/
├── backend/                       Spring Boot application and tests
├── frontend/                      Angular client
├── docker/docker-compose.yml      PostgreSQL, RabbitMQ; Kafka and Kafka UI with a profile
├── docs/architecture/
│   ├── phase-2.md                 Phase 2 design notes, with the M0 changes marked
│   └── phase-3-m0.md              Phase 3 M0 changes, test evidence and open checks
├── .github/workflows/             Backend CI
└── README.md
```

<details>
<summary><strong>Backend packages</strong> (<code>backend/src/main/java/com/querypilot/</code>)</summary>

| Package | Responsibility |
|---|---|
| `client` | `LLMClient`, `DatabaseClient` and `MetadataClient`, with their Gemini and PostgreSQL implementations |
| `config` | JWT, Gemini, OpenAPI and messaging settings |
| `constant` | Shared constants |
| `controller` | REST controllers |
| `dto` | Request and response objects |
| `entity`, `repository` | JPA entities and repositories for users, history and saved queries |
| `exception` | Custom exceptions and the global handler |
| `export` | CSV and Excel writers |
| `mapper` | Entity and DTO mapping |
| `prompt` | Prompt construction |
| `query.job` | Phase 2: `QueryJob`, state machine, processor, dispatchers, RabbitMQ consumer, Kafka publisher and listener |
| `security` | Security configuration and JWT filter |
| `service` | Business logic, including `QueryService` |
| `util` | Shared helpers |
| `validator` | SQL validation |

</details>

<details>
<summary><strong>Frontend packages</strong> (<code>frontend/src/app/</code>)</summary>

| Package | Responsibility |
|---|---|
| `core/guards`, `core/interceptors` | Route protection and JWT attachment |
| `core/layout` | Navbar, sidebar, footer and main layout |
| `core/services` | Authentication, query, history, saved query and notification services |
| `features/auth` | Login and registration |
| `features/dashboard` | Dashboard |
| `features/query` | Query console and save dialog |
| `features/history` | History page and detail dialog |
| `features/saved-queries` | Saved queries page, rename and detail dialogs |
| `features/profile` | Profile page |
| `shared` | Reusable components, models and utilities |

</details>

---

## Project Status and Roadmap

| Milestone | Status |
|---|---|
| V1 backend: authentication, metadata, prompt, Gemini, validation, execution, history, saved queries, export | Complete |
| Angular client for V1 | Complete |
| Phase 2: asynchronous jobs, RabbitMQ, Kafka, Docker Compose infrastructure | Implemented, and stabilised in M0 |
| Phase 3 M0: job-owner fix, atomic claiming, separate Kafka switch, backend CI | Implemented, not fully accepted: [open checks](docs/architecture/phase-3-m0.md#outstanding-acceptance-checks) remain |

**Possible later work, not implemented here:**

- live job status with server-sent events
- asynchronous jobs in the Angular client
- database-enforced read-only execution and a separate target database
- database migrations and a container image for the application
- more reliable event delivery, for example with a transactional outbox

---

## Documentation

- [Backend README](backend/README.md): backend structure, configuration and run instructions
- [Phase 2 architecture](docs/architecture/phase-2.md): detailed design of asynchronous jobs and messaging
- [Phase 3 M0](docs/architecture/phase-3-m0.md): stabilisation changes, test evidence and open checks

---

## Contributing

Contributions are welcome. Please open an issue to discuss the change before submitting a pull request.

---

## License

Distributed under the MIT License.
