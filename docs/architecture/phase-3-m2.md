# Phase 3 — M2: Spring Boot 3.2.4 → 4.2.1 platform migration

**Status:** Implemented and validated in isolation, including real RabbitMQ and Kafka brokers, separately (E7, E8) and together (AC-2). AC-3 (packaged jar and CI) is closed. The integration with the JOB-1 fix (gate G8) was validated and accepted on 2026-12-29 (see *JOB-1 + M2 integration validation*). It was merged into the M2 branch on 2026-12-31 through [PR #24](https://github.com/the-illuminatus/Spring_backend_based_NLP-AI/pull/24) (merge commit `adcbe82217a28f8afcd435ca5a0765a7acb69200`). M2 is not merged into `main`. Merging into `main` and deployment are separate decisions and are not approved. ADR-001 Part A was approved on 2026-12-25 for M2 development and validation only.
- **Branch:** `feature/phase3-m2-platform-migration`, created from the M0 commit `41a66491bfeeffbc2d1b18ba862625b9997b8ed4`.
- **Integration branch:** `integration/job1-m2-boot421`, merge commit `ac45f3819eea201f65d1dd9808a25a8e8632655d` (M2 `eb145ef` + JOB-1 `65703a0`). GitHub CI passed (see *JOB-1 + M2 integration validation*). Merged into M2 on 2026-12-31. Not approved for deployment.
- **Production baseline:** Spring Boot 3.2.4. It is **not** replaced. This branch is not approved for merge into `main` or for deployment.
- **Spring AI (ADR-001 Part B):** not part of M2.

The migration is **not production-ready**. Completed validation and the open gates are listed at the end of this document.

## Platform versions

All versions below come from `mvn dependency:tree` on the final POM.

| Component | Boot 3.2.4 (baseline) | M2 |
|---|---|---|
| Spring Boot | 3.2.4 | 4.2.1 |
| Spring Framework / Security | 6.1.5 / 6.2.3 | 7.1.1 / 7.2.1 |
| Jackson | 2.15.4 | 3.1.9 (`tools.jackson`) for MVC and job results; 2.21.9 (`com.fasterxml`) kept via `spring-boot-jackson2` |
| Hibernate ORM | 6.4.4 | 7.4.18 |
| PostgreSQL JDBC | 42.6.2 | 42.7.15 |
| Spring AMQP / amqp-client | 3.1.3 / 5.19.0 | 4.2.1 / 5.37.1 (now brings Netty 4.2 transitively) |
| spring-kafka / kafka-clients | 3.1.3 / 3.6.1 | 4.2.1 / 4.4.0 |
| Tomcat | 10.1.19 | 11.0.30 |
| springdoc-openapi | 2.5.0 (OpenAPI 3.0) | 3.3.0 (OpenAPI 3.1) |
| JUnit / Mockito / H2 (test) | 5.10.2 / 5.7.0 / 2.2.224 | 6.1.3 / 5.24.0 / 2.5.252 |

## Summary of changes

### 1. Migration (mechanical)

**`pom.xml`:**
- parent `4.2.1`;
- `spring-boot-starter-web` → `spring-boot-starter-webmvc`;
- `spring-boot-starter-amqp` → `spring-boot-starter-rabbitmq`. The old starter still resolves, but without the RabbitMQ auto-configuration.
- `spring-kafka` → `spring-boot-starter-kafka`;
- new `spring-boot-jackson2` (existing Jackson 2 injection points), `spring-boot-restclient` (`RestTemplateBuilder`), `spring-boot-starter-webmvc-test` and `spring-boot-starter-security-test`. Without the security-test starter, `@WithMockUser` is not applied to MockMvc and requests get 401.
- springdoc `3.3.0`.

**Main code:**
- `RabbitAutoConfiguration` / `KafkaAutoConfiguration` moved packages. This affects the imports in `QueryJobMessagingConfig` and `QueryEventsKafkaConfig`, and the two `spring.autoconfigure.exclude` entries in `application.yml`.
- `GeminiClient`: `RestTemplateBuilder` package; `setConnectTimeout` / `setReadTimeout` → `connectTimeout` / `readTimeout`.
- `SecurityConfig`: `new DaoAuthenticationProvider(customUserDetailsService)`.
- `application.yml`: `spring.kafka.admin.properties.metadata.recovery.strategy: ${SPRING_KAFKA_ADMIN_METADATA_RECOVERY_STRATEGY:none}` (fix R-a for F-1). Kafka 4 clients default to `rebootstrap`. With no broker, the admin client then loops at startup (about 66k log lines). Verified against a real broker in E8.
- `application.yml`: `spring.kafka.producer.properties.metadata.recovery.strategy: ${SPRING_KAFKA_PRODUCER_METADATA_RECOVERY_STRATEGY:none}` (fix for KAFKA-1, see *Kafka findings*). The admin and producer settings are separate. The consumer keeps the client default.

**Tests (no assertion changed):**
- `@MockBean` / `@SpyBean` → `@MockitoBean` / `@MockitoSpyBean`;
- `AutoConfigureMockMvc` package;
- `MessageListenerContainer` package;
- `QueryJobProcessorTest` builds the processor with a Jackson 3 `JsonMapper`;
- new `KafkaAdminRecoverySettingsTest`.

### 2. Contract remediation (decisions D1–D3, D5)

| Fix | Change | Contract restored |
|---|---|---|
| C-A | `spring.jackson.datatype.datetime.write-utc-as-offset: true` | `java.util.Date` / `java.sql.Timestamp` values are written as `…+00:00`, not `…Z`. Only this one Jackson feature is changed, not `use-jackson2-defaults`. |
| C-B | `PostgresDatabaseClient` reads `Types.DATE` columns with `rs.getObject(i, LocalDate.class)`, with a fallback that converts any other `java.sql.Date` | SQL `DATE` is written as `"yyyy-MM-dd"`, never as a UTC instant (which named the previous day east of UTC). |
| C-C | `QueryJobProcessor` serialises job results with the application's Jackson 3 `JsonMapper`, the same bean Spring MVC uses | Synchronous V1 rows and asynchronous job rows have one representation. Stored `result_json` is never re-read or rewritten. |
| C-D/C-E | `SecurityConfig` disables Spring Security CORS and adds one `CorsFilter` with `SameOriginOnlyCorsProcessor` after `HeaderWriterFilter` | Same-origin-only policy: `Vary` on every response, 403 for every cross-origin preflight, no `Access-Control-*` header. See `cors-policy.md`. |

## Intentional behaviour differences from Boot 3.2.4

Each one is OBSERVED and pinned by a test unless marked otherwise (see BD-6 for a status that is observed but not pinned).

| # | Difference | Where | Notes |
|---|---|---|---|
| BD-1 | PostgreSQL `DATE` beyond year 9999, BC dates and `±infinity` are written as ISO `LocalDate` text: `"+10000-01-01"`, `"-0043-03-15"`, `"+999999999-12-31"` / `"-999999999-01-01"` | V1 + job results, CSV/Excel | Each 3.2.4 value was wrong or meaningless (`"0000-01-01"`, era lost, zone-dependent dates for infinity). |
| BD-2 | H2 only: dates before 1582-10-15 are now the true date. 3.2.4 shifted them by up to 10 days, e.g. `DATE '1500-03-01'` → `1500-02-19`. | Test database only; also visible in CSV/Excel | OBSERVED in JSON and in CSV/Excel (E5). |
| BD-3 | PGobject values (json, jsonb, inet, interval) in new results have a different property order: `{"null":…,"type":…,"value":…}` | V1 + job results | Same JSON value. A client comparing raw strings would notice. |
| BD-4 | Values with no properties are written as `{}` in job results. Jackson 2 failed on these; V1 on Boot 4 already wrote `{}`. | Job results | No JDBC type tested produces such a value (INFERRED). |
| BD-5 | `interval` text comes from pgjdbc 42.7.15: `"1 days 2 hours 3 mins 4 secs"`, not `"0 years 0 mons 1 days …"` | V1 + job results | This is a driver change and is not remediated (C-F). |
| BD-6 | HTTP `TRACE` returns 401 with the JSON envelope; 3.2.4 returned 400 with an empty body | All paths | C-G, decision D4. It is tracked separately. Neither version echoes the request or lists `TRACE` in `Allow`. The two status codes were OBSERVED during the contract investigation but are **not pinned**: `CorsAndTraceEmbeddedServerTest` accepts any 4xx status. |
| BD-7 | `/v3/api-docs` is OpenAPI **3.1** (springdoc 3.3.0); it was 3.0 | API docs | F-2. Its effect on clients and tools that consume the OpenAPI document is NOT VERIFIED. |
| BD-8 | New PostgreSQL schemas created by Hibernate 7 (`ddl-auto` create / create-drop, or `update` on an empty database) use `bigint generated by default as identity` for IDs; Hibernate 6.4 created `bigserial` | DDL only | E2 (offline script comparison). On an existing schema created by Hibernate 6.4.4, Hibernate 7 changed nothing (E6). |
| BD-9 | CSV/Excel export is unchanged apart from BD-1/BD-2 date values | Export | E5 on H2. Export from PostgreSQL is INFERRED: it uses the same `LocalDate` path. |

**Not changed:**
- The JSON envelope, field names and error codes, and the timestamp text for normal values: 39 contract tests, golden files unchanged.
- The RabbitMQ `QueryCommand` message (body, content type, encoding, `__TypeId__` header) and the Kafka event JSON: `MessagingPayloadContractTest`, captured on 3.2.4.
- Stored `query_job.result_json` text, which is returned verbatim.
- `timestamp without time zone` remains read in the JVM zone (pre-existing behaviour).

## Automated test evidence (offline, local)

| Run | Result |
|---|---|
| M0 commit + contract tests on Boot 3.2.4 | 117 run, 0 failures |
| `MessagingPayloadContractTest` on Boot 3.2.4 | 5 / 5 |
| Migration only (before the remediation fixes), Boot 4.2.1 | 124 run, **6 failures**: exactly the known C-A, C-B and C-D contract cases |
| Migration + fixes, no PostgreSQL password (PostgreSQL class skipped) | 187 run, 0 failures, 24 skipped |
| Migration + fixes, read-only `querypilot_s1`, JVM zones Asia/Kolkata, UTC and America/Los_Angeles | 187 run, 0 failures, 0 skipped, in each zone |
| **Final M2 code, including the KAFKA-1 fix**, read-only `querypilot_s1`, default JVM zone | **188 run, 188 passed, 0 failures, 0 errors, 0 skipped** |
| **JOB-1 + M2 integration**, no PostgreSQL password (PostgreSQL class skipped) | **219 run, 195 passed, 0 failed, 24 skipped** |

The 187-test rows are earlier runs, before the KAFKA-1 fix added one test. The run in three JVM zones was not repeated after that fix.

The new test classes are:
- `CorsPolicyContractTest` (16);
- `CorsAndTraceEmbeddedServerTest` (5);
- `JdbcDateTimePostgresContractTest` (24);
- `JdbcDateTimeH2ContractTest` (12);
- `SyncAsyncResultEquivalenceTest` (2);
- `HistoricalJobResultCompatibilityTest` (4);
- `MessagingPayloadContractTest` (5);
- `KafkaAdminRecoverySettingsTest` (3).

**PostgreSQL contract tests.** `JdbcDateTimePostgresContractTest` runs only when `QP_PROBE_PG_PASSWORD` is set. Otherwise every test in the class is skipped (`assumeTrue`). Before it uses the connection it checks that the connection is read-only:
- it connects only to `jdbc:postgresql://localhost:5432/querypilot_s1`;
- with `readOnly=true` and `readOnlyMode=always`;
- it refuses to run unless `current_database()` is `querypilot_s1` and `transaction_read_only` is `on`;
- it always rolls back;
- it issues SELECT statements only.

## Remaining deprecations

Found by compiling with `-Xlint:deprecation`. On Boot 3.2.4 the same compile reports only the `withExactBigDecimals` warning.

| Location | API | Status |
|---|---|---|
| `GeminiClient` | `RestTemplate`, `RestTemplateBuilder` | Deprecated **for removal** (Framework 7.1 / Boot 4.2) |
| `QueryJobMessagingConfig` | `Jackson2JsonMessageConverter` | Deprecated **for removal** (Spring AMQP 4) |
| `GlobalExceptionHandler:100` | `HttpStatus.UNPROCESSABLE_ENTITY` | Deprecated (renamed to `UNPROCESSABLE_CONTENT`); the status code is unchanged |
| `ContractJson` (test) | `JsonNode.fields()`, `JsonNodeFactory.withExactBigDecimals` | Deprecated (Jackson 2.21) |

Jackson 2 is still used by:
- `GeminiClient`;
- `KafkaQueryEventEmitter`;
- `QueryLifecycleListener`;
- `QueryJobMessagingConfig`;
- the security 401/403 handlers.

It is provided by `spring-boot-jackson2`. Moving these to Jackson 3, and `GeminiClient` to `RestClient`, is follow-up work. It is not part of M2.

## Isolated validation (E6–E8, AC-2 and AC-3)

These runs used disposable databases and local single-node brokers. The evidence is kept outside the repository. They are not a certification of any production environment.

| Item | Verified | Not verified |
|---|---|---|
| **E6** PostgreSQL / Hibernate: **PASS** | Against a schema created by Hibernate 6.4.4 on PostgreSQL 17.10, Hibernate 7.4.18 started with `validate` and with `update`. It executed no DDL and the schema was unchanged. Inserts and reads worked on all four tables with the existing `bigserial` IDs. | The real development and production schemas, which may have drifted; other PostgreSQL versions (Compose uses 16); real data volumes. |
| **E7** RabbitMQ 3.13.7: **PASS** | Queue declaration, publishing, manual acks, one requeue then dead-lettering, duplicates of finished jobs, malformed messages, and recovery from a closed connection. Messages passed between 3.2.4 and 4.2.1 in both directions (message format only; this does not allow both versions to consume the queue together, see *E2*). | TLS, a cluster, other broker versions. A broker restart was not tested in E7; AC-2 covers a graceful one. |
| **E8** Kafka 3.8.0 (KRaft): **PASS after the KAFKA-1 fix** | Topic creation, publishing, consuming, outage and recovery. Events passed between 3.2.4 and 4.2.1 in both directions. The admin setting `none` works with the broker up and down. Consumer-group takeover from 4.2.1 to 3.2.4. | Consumer-group takeover from 3.2.4 to 4.2.1 (covered later by AC-2), several brokers or partitions, TLS/SASL, other broker versions, a full producer buffer, a producer idle for over 5 minutes before an outage. |

**Limits shared by E7 and E8:**
- E7 ran with Kafka events off, and E8 ran with in-process jobs. AC-2 closed this gap by running both brokers together.
- The E8 application ran from compiled classes, not from the packaged jar.

**Other E7 findings:**
- JOB-1 (a duplicate delivery can fail a running job) was reproduced on **both** 3.2.4 and 4.2.1 with two consumers. It is a pre-existing defect. The M2 version tested in E7 did not contain the fix. M2 contains it since 2026-12-31 (commit `65703a0`, PR #24).
- `Jackson2JsonMessageConverter` in Spring AMQP 4.2.1 no longer trusts all packages when it decodes from the `__TypeId__` header alone. The application's listener passes the target type, so it is not affected.

### AC-2: RabbitMQ and Kafka together (PASS, 2026-12-29)

The full application ran at commit `c44459f` with real RabbitMQ 3.13.7 and Kafka 3.8.0 brokers. `querypilot.messaging.enabled=true` was set and the Kafka switch was left unset, so Kafka was enabled by the application's own default. The model was a local stub. No application code or configuration was changed. The evidence is in `spikes/m2-implementation/evidence/ac2-simultaneous-brokers/` (outside the repository; start with `00-INDEX.md`).

| Run | Checks passed |
|---|---|
| Boot 4.2.1, `dev` profile, all scenarios | 42 of 42 |
| Boot 4.2.1, `prod` profile (`ddl-auto: validate`): startup, basic jobs, cross-check | 20 of 20 |
| Boot 3.2.4 control, same scenarios as the `dev` run | 41 of 41 (the producer recovery check does not apply) |

**No functional regression against Boot 3.2.4 was found.** Results of the 4.2.1 `dev` run:

| Scenario | Result |
|---|---|
| Concurrent load: 120 jobs, 20 synchronous queries and 6,000 additional Kafka events | Every job and event was processed exactly once. No pool, timeout or serialisation error. |
| RabbitMQ restarted gracefully, Kafka up | The 1 running and 3 queued jobs all completed once. The listener reconnected 3.8 s after the broker was ready (3.2.4: 0.9 s; the retry interval is 5 s). |
| Kafka stopped for 54 s, RabbitMQ up | Jobs kept completing. All 9 delayed events arrived within 14.0 s of the broker being ready (3.2.4: 17.9 s). |
| Kafka killed, down for 45 s, RabbitMQ up | Jobs kept completing. All 6 delayed events arrived within 1.6 s (3.2.4: 0.8 s). |
| Both brokers down | Synchronous queries still worked. Both connections recovered without an application restart. |
| Whole run: 137 jobs, 409 events | No loss, no duplicate result or event, dead-letter queue empty. |

**Consumer-group takeover from 3.2.4 to 4.2.1** (`prod` run): M2 continued from the offset committed by 3.2.4. It consumed the one waiting event and replayed nothing.

**Limits of AC-2:**
- **JOB-1 was not triggered.** The M2 version tested in AC-2 did not contain the fix; M2 contains it since 2026-12-31 (PR #24). The job in flight finished before RabbitMQ returned, so its redelivery was ignored as a duplicate of a finished job.
- **Jobs submitted while RabbitMQ is unavailable fail immediately** ("The service is busy"). They are not queued. Both versions behave this way.
- **Kafka outages longer than 120 s** were not repeated. They remain a known limitation on both versions (see *Kafka findings*).
- **The packaged jar was not used.** The application ran from compiled classes. AC-3 tested the jar later, but without brokers.
- **Not tested:** a RabbitMQ crash, clusters, TLS.
- **Timings are single measurements on one laptop.** They are not performance results.

### AC-3: packaged jar and CI (CLOSED, 2026-12-29)

Both parts were run on commit `74dd758f0b33b0e2868289b8aacf6b4e0a2cbe70` and accepted by the project owner. The evidence for the jar is in `spikes/m2-implementation/evidence/ac3-packaged-jar/` (outside the repository; start with `00-INDEX.md`).

**AC-3 is not a broker test.** AC-2 tested real RabbitMQ and Kafka brokers, with the application running from compiled classes. AC-3 tested the packaged jar without any broker. AC-3 did not run the packaged jar against real brokers; the integration validation did so later.

**GitHub CI: passed.** [Run 52448993869](https://github.com/the-illuminatus/Spring_backend_based_NLP-AI/actions/runs/52448993869) ran `mvn test` on Linux with Java 21. CI does not build or start the jar; that was done locally.

**Local build: passed.** `mvn package` ran 188 tests: 0 failures, 0 errors, **24 skipped**. It produced `querypilot-1.0-SNAPSHOT.jar` (110 MB, Spring Boot 4.2.1, no DevTools or H2).

The jar was started with `java -jar` against a new PostgreSQL 17.10 database, with its own user that is not a superuser:

| Run | Result |
|---|---|
| `prod` profile (`ddl-auto: validate`), empty database | Refused to start (missing table), exit code 1. Nothing was created. |
| `dev` profile (`ddl-auto: update`), same database | Started in 10.3 s and created the 4 tables. Authentication, metadata, queries, exports, jobs, history, saved queries, OpenAPI and Swagger UI worked. |
| `prod` profile, schema created by the `dev` run | Started in 7.1 s. The schema was unchanged and the existing data was readable. |
| `prod` profile, messaging on, no broker reachable | Started in 47.6 s. Synchronous queries worked. A submitted job failed after about 10 s ("The service is busy"). |

- **Shutdown:** the three runs that started stopped cleanly on Ctrl+C. The web server and the database pool were closed, and a query in progress finished first.
- **Health:** the application has no Spring Boot Actuator. `GET /api/v1/metadata/health`, which needs a login and reads the database, returned `UP`.
- **Checks:** 65 of 66 passed. The failed check expected no unexpected ERROR in the log. Its cause is the follow-up below.

**Follow-up, not blocking: an unknown URL returns 500 instead of 404.** `GlobalExceptionHandler` has no case for `NoResourceFoundException`, so its general handler answers 500 and logs an ERROR. The handler is identical in M0, so the issue predates M2 (INFERRED: it was not reproduced on 3.2.4).

**Limits of AC-3:**
- **The 24 skipped tests** are `JdbcDateTimePostgresContractTest`, which needs a local PostgreSQL password. They do not run in CI either. They last passed locally on the final M2 code (see *Automated test evidence*).
- **Not tested:** the real schemas (G1), a real Gemini call or Gemini timeouts (G5), the Angular UI (G6), and the jar on Linux. The model was a local stub.
- **Timings are single measurements on one laptop.**

### Kafka findings

**KAFKA-1: events lost during a short broker outage (migration regression, fixed in M2).**
- **Symptom:** before the fix, every event sent during a short outage was lost, and each job submission waited about 5 s. Job results were not affected.
- **Root cause:** Kafka 4 clients default to `metadata.recovery.strategy=rebootstrap`. After losing the broker, the producer drops its cached topic metadata, so each `send` blocks for `max.block.ms` (5 s) and then fails. The 3.2.4 client keeps the metadata and buffers the events. The admin setting does not cover the producer.
- **Fix:** the producer now also uses `none`. `KafkaAdminRecoverySettingsTest` fails if the setting is removed.

Measured with a real broker, two jobs (six events) per outage unless noted:

| Build | Outage | Submission time | Events delivered |
|---|---|---|---|
| Boot 3.2.4 | 47 s | 0.02–0.04 s | 6 of 6 |
| M2 before the fix | 47 s | 5.02 s | **0 of 6** |
| M2 fixed, 3 runs | 45–47 s | 0.01–0.03 s | 6 of 6 in each run, no duplicates |
| M2 fixed, broker killed | 67 s | 0.01 s | 6 of 6, no duplicates |
| Boot 3.2.4 and M2 fixed | 166 s | 0.01–0.03 s | 0 of 6 on both |
| Boot 3.2.4 and M2 fixed, broker down since startup (one job) | – | about 5.1 s | 0 of 3 on both |

Limits that remain:
- Events that wait longer than `delivery.timeout.ms` (120 s) are lost. They are held in memory, so they should also be lost if the application stops (INFERRED).
- If Kafka has been unreachable since startup, events are lost and each submission waits about 5 s.
- The consumer keeps the client default and logs about one reconnect per second during an outage; 3.2.4 did not. No long soak test was run.
- With `none`, a client should not find a cluster whose broker addresses have all changed until the application restarts (INFERRED). Review this setting before using a multi-broker cluster.

**KAFKA-2: topic not created if Kafka starts after the application (existing limitation on both versions, open).** `KafkaAdmin` tries to create the topic once, at startup. If the broker allows automatic topic creation, as the Compose file does, the broker creates the topic instead. If not, events fail until the application is restarted. This was observed on 3.2.4 and 4.2.1.

## JOB-1 + M2 integration validation

**Status: accepted by the project owner on 2026-12-29.** This closes gate G8. It does not make the application production-ready (see *Production readiness*).

All stages tested commit `ac45f3819eea201f65d1dd9808a25a8e8632655d`. They were local runs with isolated databases and brokers, and a local stub replaced the model. CI performed none of them. Stages 2A and 2B ran the packaged jar (SHA-256 `dc8e6bc67f4e9a560f6bd655bf7303b9ead40518397c48354c810411c3985cf9`) as two instances with the `prod` profile and the default recheck settings (40 × 15 s).

**GitHub CI: passed, separately from these stages.** Workflow `backend-ci`, [run 52492600022](https://github.com/the-illuminatus/Spring_backend_based_NLP-AI/actions/runs/52492600022), was started by the push of commit `adaa149b7d7de243bc99b2bad6b513f866d764a3`. Its only job, `test`, ran `mvn test` successfully. It used H2 and mocked brokers, so it did not repeat the PostgreSQL, RabbitMQ, Kafka or packaged-jar validation. The integration test counts (219 run, 195 passed, 24 skipped) come from the local run; the CI log was not checked for counts.

**After the merge into M2:** the same workflow passed on the merge commit `adcbe82` ([run 52906407192](https://github.com/the-illuminatus/Spring_backend_based_NLP-AI/actions/runs/52906407192)). The merge commit has exactly the same files as the last integration commit `facaa7d`. The local server stages were not repeated.

**Merge:** two text conflicts were resolved, in the imports of `QueryJobMessagingConfig` and the class comment of `QueryJobProcessor`. One M2 test expectation was changed: when a result cannot be serialised, the job now becomes `FAILED` instead of staying `RUNNING`, as JOB-1 intends (`HistoricalJobResultCompatibilityTest`).

### Stage 1: PostgreSQL 17.10 (PASS)

| Check | Result |
|---|---|
| `JdbcDateTimePostgresContractTest` | 24 of 24. It ran against an isolated database with synthetic rows, not the retained `querypilot_s1`. |
| Existing JOB-1 and job lifecycle tests on PostgreSQL | 46 of 46 |
| Row lock | Hibernate 7 sends `SELECT … FOR NO KEY UPDATE`. A second worker waits for the first one and then keeps its result. |
| Competing workers | 15,000 rounds, 4 workers each: no job was finalised twice. |
| Control with the lock removed (disposable copy) | All 6,000 rounds failed, so the test does detect a missing lock. |

### Stage 2A: RabbitMQ 3.13.7 (PASS after a rerun of scenario F)

The first run **stopped at 60 of 61 checks**. The failed check allowed at least 14.9 s between two log lines and measured 14.733 s. The cause was the test's use of log timestamps, not an early recheck. The check was replaced by a cumulative one, and scenario F was rerun in full: **14 of 14**. The first run is kept as evidence.

| Scenario | Result |
|---|---|
| A. Basic workflow | Both instances returned identical answers. |
| B. Duplicates of a running job | Parked in the recheck queue. One model call; the original worker finished the job. |
| C. Two competing instances | 400 jobs, 4 copies each: every job ran once and was finalised by the instance that claimed it. |
| D. Duplicates of finished jobs | Acknowledged; rows unchanged. |
| E. Recheck queue | Durable, persistent messages, 15 s delay, body and type header kept. |
| F. Worker killed (rerun) | `FAILED` after 601.2 s and exactly 40 rechecks, one dead-lettered message. |
| G. RabbitMQ restart and kill | Parked messages survived both. |
| H. Unknown job, missing recheck queue, refused parking | Dead-lettered, not lost. |

**Restarted instance:** scenario F did not show that the killed instance processed jobs itself after its restart. A separate check closed this gap: **11 of 11**. The restarted instance A won 3 of 6 jobs against B, and then processed one job as the only consumer.

### Stage 2B: Kafka 3.8.0 with RabbitMQ (PASS, 106 of 106 checks)

**175 jobs produced 525 events. No event loss or duplication was observed:** every event was stored once and consumed once.

| Scenario | Result |
|---|---|
| Both instances killed while their consumers were idle (all events already consumed) | After the restart, consumption continued from the committed offset. No event was read twice. |
| Instance owning the partition killed while its consumer was idle | The other instance took over the partition and consumed the events published after the kill. It had caught up 43 s after the kill. |
| Kafka stopped (53 s) and killed (58 s) | All 24 jobs submitted during the outages completed. Their events arrived afterwards. |
| JOB-1 with Kafka on: duplicates | 60 jobs, 4 copies each: every job ran once, with no extra events. |
| JOB-1 with Kafka on: worker killed | `FAILED` after **600.4 s and 40 rechecks**, with one `QUERY_FAILED` event. |
| After all outages | Both instances processed jobs. |

**Limit of the consumer tests:** no consumer was killed while it was processing an event. These results do not validate in-flight consumption, redelivery of an unfinished event or recovery from a crash during event processing.

**Not tested in Stage 2B:**
- Outages exceeding the configured 120-second producer delivery timeout were not tested. Events that cannot be delivered before the producer gives up may be lost.
- An instance that crashes with unsent events.
- A consumer killed while it processes events, including redelivery and recovery afterwards.
- RabbitMQ and Kafka failing at the same time. AC-2 covered this on M2 without JOB-1.
- Several brokers, and instances on separate machines.

### Accepted follow-ups

**1. Kafka events can be stored out of order.**
- **What happens:** `QUERY_REQUESTED` can be stored after `QUERY_STARTED` or `QUERY_COMPLETED`.
- **Observed:** in 5 of 175 jobs in Stage 2B. Four were submitted during a Kafka outage; one was the first job after an instance restart.
- **Root cause:** different application instances publish the events of one job independently. Kafka preserves record order within a partition, but independent producers do not have a coordinated global ordering guarantee. Events from different application instances can therefore arrive at the broker in an order different from their logical lifecycle order.
- **Origin:** pre-existing. The event, emitter and listener classes are identical in M0, M2 and the integration commit; M2 changed only an import in the Kafka configuration class and the client settings described under *Kafka findings*. The behaviour itself was observed only on the integration commit.
- **Impact today:** no production dependency on the order was identified. `QueryLifecycleListener.latestEvent()` could return an outdated event, but only tests call it.
- **For future consumers:** do not assume a global event order. Sorting by timestamp and validating state transitions are possible mitigations, not guarantees.

**2. A job can stay `RUNNING` indefinitely (JOB-1).**
- **What happens:** if the worker dies and the recheck queue is unavailable, the message reaches the dead-letter queue, but nothing marks the job `FAILED`.
- **Evidence:** in Stage 2A, a job without a live worker was simulated while the recheck queue was missing. It was still `RUNNING` 20 s later. That it stays so indefinitely follows from the code; it was not observed over a longer time.
- **Classification:** an operational recovery limitation. A message in `query.process.dlq` whose job is still `RUNNING` is the sign to look for.
- **Possible solution:** a future stale-job recovery mechanism.
- **Related:** a database outage can have the same effect (see *E1* below).

### Risks recorded after the merge

Recorded on 2026-12-31. Both come from **reading the code**. Neither has been tested, and neither is fixed.

**E1. A database outage can leave a job `RUNNING` (outstanding engineering risk).**
- **Cause:** if the database is unavailable while a job is claimed or while its result is saved, the job state cannot be updated.
- **If the original worker died:** RabbitMQ redelivers its message. If the claim then fails because the database is down, the message is dead-lettered, because it is already a redelivery.
- **If the original worker is alive:** it finishes the work but can save neither the result nor `FAILED`. Its message is requeued once. If the database is still down at the redelivery, the message is dead-lettered. If the message was already a redelivery, it is dead-lettered at once.
- **Why the job is not marked `FAILED`:** before dead-lettering, the consumer calls `QueryJobProcessor.failQuietly`. This method deliberately leaves `RUNNING` jobs unchanged, because another worker may hold them. The job therefore stays `RUNNING` even if the database is back by then.
- **Effect:** no message is left to trigger a recheck, so the job can stay `RUNNING` indefinitely. As in follow-up 2, the sign to look for is a message in `query.process.dlq` whose job is still `RUNNING`.
- **Status:** open. There is no automatic recovery.

**E2. Old and new versions must not consume the same RabbitMQ queue at the same time (operational restriction).**
- **Old version:** any build without the JOB-1 fix (`65703a0`). This includes Phase 2, M0, and M2 before `adcbe82`.
- **What can happen:** an old instance receives a message for a job that another worker is running, for example a redelivery or a message returning from `query.process.recheck`. It cannot claim the job, treats this as an error and requeues the message once. If an old instance also receives the redelivery, it marks the job `FAILED` without checking whether another worker is running it. The other worker's later result is then lost.
- **Deployment:** stop **all** old instances before starting the first new one. Do not use a rolling deployment.
- **Rollback:** the same rule applies in reverse. Stop all new instances before starting an old one.
- **Status:** this is a precaution, not a tested deployment procedure. The exchange of messages between versions in E7 tested the message format only.

### Evidence

The evidence is outside the repository, in `spikes/job1-m2-integration/`. Start with the `00-INDEX.md` in each folder. All files matched their checksums on 2026-12-29.

| Folder | Main files | SHA-256 of `manifest.sha256` |
|---|---|---|
| `stage1-postgresql/` | `results-summary.txt`, `sql-seen.txt` | `a93a397ce9042fdec3f23e0c5e59b872d845777b95ef1288384bfc3c33609e99` |
| `stage2a-rabbitmq/` | `evidence/run.txt`, `evidence/status-transitions.csv` | `49216b13f74938cd4fe0b8f327af2d27034b4f09474dd0d02446644d0ece09fd` |
| `stage2a-rabbitmq/rerun-f/` | `evidence/run.txt`, `evidence/f-raw-timestamps.json` | `f28c219270146fa9f1d8db4c790244f3ca6186c1b1718ba6515828efe3502607` |
| `stage2b-kafka/` | `run-1/run.txt`, `run-1/topic-events.tsv`, `step3-restarted-instance-A/run.txt` | `3537e938aec94f423a33e055e26127733246f79722e570e66d8a09c212ed4ec0` |

## Production readiness

**Accepting the integration is not a production-readiness decision.** Still open:

| Item | What is missing |
|---|---|
| SEC-1 | A dedicated read-only database identity for generated SQL. It now runs with the application's own database user. |
| SEC-2 | An execution timeout, row limits and read-only safeguards for generated SQL. |
| G1 | Validation against the real development and production schemas. |
| G5, G6, G7 | Gemini timeouts, the Angular UI and the `TRACE` status (see *Open gates*). |
| KAFKA-2 and long Kafka outages | See *Kafka findings*. |
| Unknown URL returns 500 instead of 404 | See AC-3. |
| JOB-2 to JOB-4 | Recorded in `phase-3-m0.md`. They were not reassessed after the JOB-1 fix. |
| Integration follow-ups 1 and 2, and the scenarios not tested in Stage 2B | See above. |
| E1 | A database outage can leave a job `RUNNING`. Not fixed and not tested. |
| E2 | Old and new versions must not run on the same queue. The stop-then-start procedure has not been tested. |

## Open gates (not verified; the migration is not production-ready)

| Gate | What is unverified | Needs |
|---|---|---|
| G1 | Hibernate 7 against the **real** development and production schemas. Prod uses `ddl-auto: validate` and dev uses `update`. E6 passed on a disposable copy of the 3.2.4 schema only. | A read-only comparison with the real schema: approval |
| G5 | Gemini timeouts through the migrated `RestTemplateBuilder`. One real call succeeded in the platform spike with an identical `GeminiClient`; no timeout was tested. | An external call or a slow stub: approval |
| G6 | Angular UI against 4.2.1 (dev proxy, OpenAPI 3.1 document) | Manual run |
| G7 | C-G (TRACE 400 → 401). By decision D4 it is handled separately from M2. | A separate task |

**When each gate is required:**
- **Before the merge into M2:** no validation gate was open. The merge was done on 2026-12-31 (PR #24).
- **Merge into `main`:** a separate decision, not approved.
- **Before deployment:** G1, compatibility with the real schemas. The deployment must also follow the restriction in *E2*.
- **Follow-up validation before production readiness:** G5 (Gemini timeouts) and G6 (Angular compatibility). They are not conditions for M2 acceptance.
- **Separate from M2:** G7.

**Closed on 2026-12-29:**
- G2, RabbitMQ and Kafka together on 4.2.1 (ADR-001 condition A-C1): passed in AC-2.
- G3, the packaged jar, and G4 (E9), CI on Boot 4.2.1: passed in AC-3.
- G8, the JOB-1 fix together with M2: passed in the integration validation.

**Carried over from M0:** JOB-1..JOB-4 and SEC-1/SEC-2 (see `phase-3-m0.md`). JOB-1 is fixed in M2 since 2026-12-31 (PR #24). The security issues SEC-1 and SEC-2 remain open; nothing in AC-2, AC-3 or the integration validation addresses them.

**README files:** the main README records the integration and its test results. Its other sections, and the backend README, still describe the Spring Boot 3.2.4 production baseline. `main` still runs that baseline, because M2 is not merged into `main`.
