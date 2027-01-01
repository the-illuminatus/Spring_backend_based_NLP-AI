# QueryPilot — Backend

This is the Spring Boot backend of QueryPilot. It turns natural-language questions into SQL with Google Gemini, validates the SQL, runs it on PostgreSQL, and provides query history, saved queries and export. For the product overview, screenshots and full-stack setup, see the root [`README.md`](../README.md).

## Project Overview

- **Status:** the V1 backend is complete and used by the Angular client. Phase 2 (asynchronous jobs, RabbitMQ, Kafka) is implemented. Phase 3 M0, which stabilises it, is implemented but [not fully accepted yet](#phase-3-m0-changes).
- **Package root:** `com.querypilot`
- **Build tool:** Maven

## Tech Stack

| Concern              | Choice                              |
|-----------------------|--------------------------------------|
| Language              | Java 21                             |
| Framework             | Spring Boot 3.2.4                   |
| Web                   | Spring Boot Starter Web             |
| Validation            | Spring Boot Starter Validation      |
| Security              | Spring Boot Starter Security        |
| Persistence           | Spring Boot Starter Data JPA        |
| Database              | PostgreSQL                          |
| Messaging (optional)  | Spring AMQP (RabbitMQ), Spring for Apache Kafka |
| Authentication        | JWT (JJWT, HS256), BCrypt           |
| API Documentation     | springdoc-openapi (Swagger UI)      |
| Spreadsheet Export    | Apache POI                          |
| Boilerplate           | Lombok                              |
| Dev experience        | Spring Boot DevTools                |
| Testing               | Spring Boot Starter Test, Spring Security Test, H2 |
| Build tool             | Maven                               |

## Prerequisites

- **Java 21** — [Adoptium downloads](https://adoptium.net/)
- **Maven** — [Install guide](https://maven.apache.org/install.html)
- **PostgreSQL** — running locally or reachable via network, for the `dev`/`prod` profiles. The Compose file uses PostgreSQL 16.
- **A Google Gemini API key** — for SQL generation
- **Docker with Compose** — optional, for the provided PostgreSQL, RabbitMQ and Kafka containers

## Project Structure

```
backend/
├── pom.xml
├── README.md
└── src/
    ├── main/
    │   ├── java/com/querypilot/
    │   │   ├── client/          # Outbound clients: LLMClient/GeminiClient, MetadataClient/PostgresMetadataClient, DatabaseClient/PostgresDatabaseClient
    │   │   ├── config/          # Spring configuration classes (JWT, Gemini, OpenAPI, messaging)
    │   │   ├── constant/        # Application, API, and security constants
    │   │   ├── controller/      # REST controllers
    │   │   ├── dto/
    │   │   │   ├── request/     # Inbound request DTOs
    │   │   │   └── response/    # Outbound response DTOs
    │   │   ├── entity/          # JPA entities
    │   │   ├── exception/       # Custom exceptions & the global @RestControllerAdvice handler
    │   │   ├── export/          # Plain CSV/Excel renderers — not Spring beans
    │   │   ├── mapper/          # Entity <-> DTO mappers
    │   │   ├── prompt/          # Prompt construction for the Prompt Engine
    │   │   ├── query/job/       # Phase 2: QueryJob, state machine, processor, dispatchers, RabbitMQ consumer, Kafka publisher and listener
    │   │   ├── repository/      # Spring Data JPA repositories
    │   │   ├── security/        # Security configuration and the JWT filter chain
    │   │   ├── service/         # Service interfaces
    │   │   │   └── impl/        # Service implementations
    │   │   ├── util/            # Shared utilities
    │   │   ├── validator/       # SQL validation
    │   │   └── QueryPilotApplication.java
    │   └── resources/
    │       ├── application.yml
    │       ├── application-dev.yml
    │       └── application-prod.yml
    └── test/
        ├── java/com/querypilot/
        │   ├── QueryPilotApplicationTests.java
        │   ├── config/          # Messaging settings, Kafka switch and broker client limits
        │   ├── controller/      # Job API and V1 regression tests
        │   ├── query/job/       # State machine, processor, ownership, duplicate delivery, RabbitMQ and Kafka tests
        │   └── service/impl/    # History owner in QueryService
        └── resources/
            └── application-test.yml
```

## API Overview

All endpoints are versioned under `/api/v1`. Every endpoint except `/auth/register`, `/auth/login` and the API documentation requires a JWT bearer token.

| Domain | Endpoints |
|---|---|
| Authentication | `POST /auth/register`, `POST /auth/login` |
| Metadata | `GET /metadata/schemas`, `GET /metadata/schemas/{schema}`, `GET /metadata/tables/{schema}/{table}`, `GET /metadata/health` |
| Prompt Engine | `POST /prompt/build` |
| Query (V1, synchronous) | `POST /query/generate`, `POST /query/export/csv`, `POST /query/export/excel` |
| Query Jobs (Phase 2, async) | `POST /queries` → `202` with a job id; `GET /queries/{id}` to poll status/result. Runs in-process by default, or through RabbitMQ when `querypilot.messaging.enabled=true`. Kafka lifecycle events have their own switch. |
| Query History | `GET /history`, `GET /history/{id}`, `DELETE /history/{id}` |
| Saved Queries | `POST /saved-queries`, `GET /saved-queries`, `GET /saved-queries/{id}`, `PUT /saved-queries/{id}`, `DELETE /saved-queries/{id}` |

`PUT /saved-queries/{id}` changes the title only. The export endpoints take a question and run the whole pipeline again, so each export is a new Gemini call and adds a history entry.

The Angular client uses the V1 endpoints and does not call the job API yet.

Every JSON response is wrapped in a standard envelope (`success`, `message`, `data`, `timestamp`); the two export endpoints return the file directly as `ResponseEntity<Resource>` with `Content-Disposition: attachment`.

For the full interactive reference — request/response schemas, try-it-out, and JWT authorization — run the app and open Swagger UI (see below).

## API Documentation (Swagger / OpenAPI)

With the application running:

- Swagger UI: `http://localhost:8080/swagger-ui/index.html`
- Raw OpenAPI document: `http://localhost:8080/v3/api-docs`

Both are publicly reachable without a token so the docs themselves can be browsed freely; calling a documented endpoint from Swagger UI's "Try it out" still requires authorizing with a JWT obtained from `/auth/login` via the **Authorize** button.

## Configuration

Configuration comes from environment variables. No real secrets are committed: the `dev` profile contains an insecure fallback JWT secret and a placeholder Gemini key, for local use only. The active profile is selected via `SPRING_PROFILES_ACTIVE` (defaults to `dev`).

| Variable                    | Used in    | Description                          | Default in `dev`                              |
|------------------------------|-----------|----------------------------------------|------------------------------------------------|
| `SPRING_PROFILES_ACTIVE`     | common    | Active Spring profile (`dev`/`prod`)   | `dev`                                           |
| `SERVER_PORT`                 | common    | HTTP port                              | `8080`                                          |
| `SPRING_DATASOURCE_URL`       | dev/prod  | JDBC URL for PostgreSQL                | `jdbc:postgresql://localhost:5432/querypilot`   |
| `SPRING_DATASOURCE_USERNAME`  | dev/prod  | Database username                      | `postgres`                                      |
| `SPRING_DATASOURCE_PASSWORD`  | dev/prod  | Database password                      | none — **must be set**                          |
| `JWT_SECRET`                  | common    | HS256 signing secret for JWTs, at least 32 bytes | insecure dev-only fallback (see `application-dev.yml`) |
| `JWT_EXPIRATION`              | common    | Access token lifetime, in milliseconds | `900000` (15 minutes)                           |
| `JWT_ISSUER`                  | common    | JWT `iss` claim                        | `QueryPilot`                                    |
| `GEMINI_API_KEY`              | common    | Google Gemini API key                  | placeholder — the application starts, but queries need a real key |
| `GEMINI_MODEL`                | common    | Gemini model name                      | `gemini-flash-latest`                           |
| `GEMINI_ENDPOINT`             | common    | Gemini API base URL                    | `https://generativelanguage.googleapis.com/v1beta/models` |
| `GEMINI_TIMEOUT`              | common    | Gemini request timeout, in milliseconds | `15000`                                        |
| `QUERYPILOT_MESSAGING_ENABLED` | common  | `false` → async query jobs run in-process, without RabbitMQ. `true` → `POST /api/v1/queries` dispatches via RabbitMQ, which is then required. See [`docs/architecture/phase-2.md`](../docs/architecture/phase-2.md). | `false` |
| `QUERYPILOT_EVENTS_KAFKA_ENABLED` | common | Publishes lifecycle events to Kafka, which is then required. `false` → no Kafka beans and no connection. | not set — follows `QUERYPILOT_MESSAGING_ENABLED` |
| `SPRING_RABBITMQ_HOST` / `_PORT` / `_USERNAME` / `_PASSWORD` | common | RabbitMQ connection — only used when messaging is enabled | `localhost` / `5672` / `guest` / `guest` |
| `SPRING_RABBITMQ_LISTENER_SIMPLE_PREFETCH` / `_CONCURRENCY` / `_MAX_CONCURRENCY` | common | Messages held per consumer, and the minimum and maximum number of consumers | `1` / `1` / `2` |
| `SPRING_KAFKA_BOOTSTRAP_SERVERS` | common | Kafka connection — only used when Kafka events are enabled | `localhost:9092` |
| `SPRING_KAFKA_PRODUCER_MAX_BLOCK_MS` | common | Longest time a publish may block its caller when Kafka is unavailable, in milliseconds | `5000` (5 seconds) |
| `SPRING_KAFKA_CONSUMER_GROUP_ID` | common | Lifecycle-events consumer group | `querypilot-lifecycle` |

The `prod` profile has **no defaults** for `SPRING_DATASOURCE_URL`, `SPRING_DATASOURCE_USERNAME`, `SPRING_DATASOURCE_PASSWORD`, `JWT_SECRET` and `GEMINI_API_KEY`, so set all five. A missing Gemini key is not reported at startup; it only shows up when a query fails.

The `prod` profile also validates the database schema instead of creating it (`ddl-auto: validate`), and the project has no migration scripts yet. All tables, including Phase 2's `query_job`, must exist before startup.

## SQL Safety

Every generated statement goes through `DefaultSQLValidator` before execution, on both V1 and V2. It accepts a single statement that starts with `SELECT` and contains no comments or blocked keywords.

This is a keyword and shape check, not a SQL parser, and **the database does not enforce read-only access**. Accepted SQL runs through `PostgresDatabaseClient` on the application's normal connection, without a read-only transaction or a restricted role. The same database holds the application's own tables, and the validator does not limit which tables are read. Details: [Security](../README.md#security) in the root README.

## V1 and Phase 2

The backend has two processing paths that share the same `QueryService` pipeline. "V1" and "V2" are names for these paths; both are served under `/api/v1`.

- **V1, synchronous:** `POST /api/v1/query/generate` runs the pipeline inside the request. Phase 2 did not change it.
- **V2, asynchronous (Phase 2):** `POST /api/v1/queries` stores a `QueryJob` and returns `202`; the caller polls `GET /api/v1/queries/{id}`.

`querypilot.messaging.enabled` selects how V2 jobs run:

| | `false` (default) | `true` |
|---|---|---|
| Dispatcher | `InProcessQueryJobDispatcher` (2–4 threads, queue of 50) | `RabbitQueryJobDispatcher` → queue `query.process` → `QueryJobRabbitConsumer` |
| Infrastructure | PostgreSQL | PostgreSQL and RabbitMQ |

`querypilot.events.kafka.enabled` selects what happens to lifecycle events. If it is not set, it follows `querypilot.messaging.enabled`, so turning on messaging alone also turns on Kafka events. Either switch can be on without the other.

| | `false` | `true` |
|---|---|---|
| Lifecycle events | Dropped by `NoOpQueryEventEmitter` | `KafkaQueryEventEmitter` → topic `query.events` → `QueryLifecycleListener` |
| Additional infrastructure | None | Kafka |

- **RabbitMQ dispatches work.** The consumer acknowledges manually, after the final job state is saved. An infrastructure failure gets one redelivery, then the message goes to `query.process.dlq`. A duplicate message for a finished job is acknowledged and ignored.
- **Kafka streams events.** `QUERY_REQUESTED`, `QUERY_STARTED`, `QUERY_COMPLETED` and `QUERY_FAILED` are sent as JSON with the job ID as the key. The consumer keeps a small in-memory projection; it never runs SQL or changes job state. If Kafka is unavailable, each publish can block its caller for up to 5 seconds; the failure is then logged and the event is lost.
- **Interrupted jobs differ by mode.** An in-process job has no stored message, so after a crash or restart it may stay `PENDING` or `RUNNING`. In RabbitMQ mode, a started job can be marked `FAILED` when its message is redelivered. Neither mode resumes a started job.
- **Not implemented:** live status with server-sent events (SSE).

### Phase 3 M0 changes

M0 stabilises the asynchronous path. It does not change the V1 endpoint.

- **Explicit job owner.** In Phase 2, query history read the user from the `SecurityContext`, which a RabbitMQ listener thread does not have, so a successful query job ended `FAILED`. The worker now passes the owner from the stored job to `QueryService` and `QueryHistoryService`.
- **Atomic claim.** A worker starts a job with one conditional update, `QueryJobRepository.claimPending`. If several workers receive the same job, only one runs the query.
- **Separate Kafka switch, limited blocking and consumer limits**, as described above.
- **Backend CI** and 31 more tests.

**Not fully accepted yet.** The owner fix is covered by automated tests with H2 and a mocked RabbitMQ channel. Checking the saved owner with a real broker is still outstanding.

**Known limitation (JOB-1).** If RabbitMQ redelivers a message while the first worker is still running the query, the job is marked `FAILED` and the first worker's later result is discarded. M0 does not fix this. A fix was developed separately in M2 (tag [`phase3-m2`](https://github.com/the-illuminatus/Spring_backend_based_NLP-AI/tree/phase3-m2)) and is not part of this version.

Design and failure handling: [`docs/architecture/phase-2.md`](../docs/architecture/phase-2.md). Changes, evidence and open checks: [`docs/architecture/phase-3-m0.md`](../docs/architecture/phase-3-m0.md).

## Running the Project

### 1. Provision PostgreSQL

Create the database that the default URL points to:

```sh
createdb querypilot
```

Or start the Compose database, which creates `querypilot` with user and password `postgres`. From the repository root:

```sh
docker compose -f docker/docker-compose.yml up -d postgres
```

### 2. Build

```sh
mvn clean install
```

### 3. Run

Set at least these variables, then start the application:

```sh
export SPRING_DATASOURCE_PASSWORD=<your-postgres-password>
export JWT_SECRET=<your-secret-of-at-least-32-characters>
export GEMINI_API_KEY=<your-gemini-key>
mvn spring-boot:run
```

To use message brokers, start the containers from the repository root. Kafka and Kafka UI are in the Compose profile `kafka` and do not start without it.

| Mode | Containers | Variables |
|---|---|---|
| RabbitMQ and Kafka | `docker compose -f docker/docker-compose.yml --profile kafka up -d` | `QUERYPILOT_MESSAGING_ENABLED=true` |
| RabbitMQ only | `docker compose -f docker/docker-compose.yml up -d` | `QUERYPILOT_MESSAGING_ENABLED=true` and `QUERYPILOT_EVENTS_KAFKA_ENABLED=false` |

These commands also start the Compose PostgreSQL on port 5432.

Or run the packaged jar directly:

```sh
java -jar target/querypilot-1.0-SNAPSHOT.jar
```

To run the `prod` profile against a database that already has the tables:

```sh
SPRING_PROFILES_ACTIVE=prod \
SPRING_DATASOURCE_URL=jdbc:postgresql://<host>:5432/<db> \
SPRING_DATASOURCE_USERNAME=<user> \
SPRING_DATASOURCE_PASSWORD=<password> \
GEMINI_API_KEY=<key> \
JWT_SECRET=<secret> \
java -jar target/querypilot-1.0-SNAPSHOT.jar
```

### 4. Test

```sh
mvn test
```

The 78 tests (47 from Phase 2, 31 added in M0) use an in-memory H2 database in PostgreSQL-compatibility mode, mocks and Spring test contexts. They need no external database, broker or Gemini key. What they cover, and what they do not, is described under [Testing and Verification](../README.md#testing-and-verification) in the root README.

The [backend CI workflow](../.github/workflows/backend-ci.yml) runs `mvn -B -ntp test` with Java 21 on GitHub Actions, for pushes and pull requests that change `backend/` or the workflow itself.

## Roadmap

See [Project Status and Roadmap](../README.md#project-status-and-roadmap) in the root README.
