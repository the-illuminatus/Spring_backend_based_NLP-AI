# Phase 3 — M2: Spring Boot 3.2.4 → 4.2.1 platform migration

**Status:** Development and offline validation only (ADR-001 Part A, approved 2026-12-25 for M2 development and validation).
- **Branch:** `feature/phase3-m2-platform-migration`, created from the M0 commit `41a66491bfeeffbc2d1b18ba862625b9997b8ed4`.
- **Production baseline:** Spring Boot 3.2.4. It is **not** replaced. This branch is not approved for merge or deployment.
- **Spring AI (ADR-001 Part B):** not part of M2.

The migration is **not production-ready**. The open gates are listed at the end of this document.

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
- `application.yml`: `spring.kafka.admin.properties.metadata.recovery.strategy: ${SPRING_KAFKA_ADMIN_METADATA_RECOVERY_STRATEGY:none}` (fix R-a for F-1). Kafka 4 clients default to `rebootstrap`. With no broker, the admin client then loops at startup (about 66k log lines). This is **provisional** until verified against a real broker.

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

Each one is OBSERVED and pinned by a test unless marked otherwise.

| # | Difference | Where | Notes |
|---|---|---|---|
| BD-1 | PostgreSQL `DATE` beyond year 9999, BC dates and `±infinity` are written as ISO `LocalDate` text: `"+10000-01-01"`, `"-0043-03-15"`, `"+999999999-12-31"` / `"-999999999-01-01"` | V1 + job results, CSV/Excel | Each 3.2.4 value was wrong or meaningless (`"0000-01-01"`, era lost, zone-dependent dates for infinity). |
| BD-2 | H2 only: dates before 1582-10-15 are now the true date. 3.2.4 shifted them by up to 10 days, e.g. `DATE '1500-03-01'` → `1500-02-19`. | Test database only; also visible in CSV/Excel | OBSERVED in JSON and in CSV/Excel (E5). |
| BD-3 | PGobject values (json, jsonb, inet, interval) in new results have a different property order: `{"null":…,"type":…,"value":…}` | V1 + job results | Same JSON value. A client comparing raw strings would notice. |
| BD-4 | Values with no properties are written as `{}` in job results. Jackson 2 failed on these; V1 on Boot 4 already wrote `{}`. | Job results | No JDBC type tested produces such a value (INFERRED). |
| BD-5 | `interval` text comes from pgjdbc 42.7.15: `"1 days 2 hours 3 mins 4 secs"`, not `"0 years 0 mons 1 days …"` | V1 + job results | This is a driver change and is not remediated (C-F). |
| BD-6 | HTTP `TRACE` returns 401 with the JSON envelope; 3.2.4 returned 400 with an empty body | All paths | C-G, decision D4. It is tracked separately. Neither version echoes the request or lists `TRACE` in `Allow`. |
| BD-7 | `/v3/api-docs` is OpenAPI **3.1** (springdoc 3.3.0); it was 3.0 | API docs | F-2. Its effect on clients and tools that consume the OpenAPI document is NOT VERIFIED. |
| BD-8 | New PostgreSQL schemas created by Hibernate 7 (`ddl-auto` create / create-drop, or `update` on an empty database) use `bigint generated by default as identity` for IDs; Hibernate 6.4 created `bigserial` | DDL only | E2 (offline script comparison). The effect on **existing** schemas is open gate G1. |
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

The new test classes are:
- `CorsPolicyContractTest` (16);
- `CorsAndTraceEmbeddedServerTest` (5);
- `JdbcDateTimePostgresContractTest` (24);
- `JdbcDateTimeH2ContractTest` (12);
- `SyncAsyncResultEquivalenceTest` (2);
- `HistoricalJobResultCompatibilityTest` (4);
- `MessagingPayloadContractTest` (5);
- `KafkaAdminRecoverySettingsTest` (2).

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

## Open gates (not verified; the migration is not production-ready)

| Gate | What is unverified | Needs |
|---|---|---|
| G1 (E6) | Hibernate 7 against the **existing** PostgreSQL schema. Prod uses `ddl-auto: validate`, dev uses `update`, and the existing ID columns are `bigserial` (BD-8). All entities use `GenerationType.IDENTITY`, so inserts should work with both column kinds (INFERRED). | A disposable PostgreSQL database built with the 3.2.4 schema: approval |
| G2 (E7) | RabbitMQ with a real broker (V7): listener, acks, redelivery, dead-lettering, the Netty-based amqp-client 5.37.1 | Docker or a broker: approval |
| G3 (E8) | Kafka with a real broker (T5/T6) and fix R-a against a reachable broker (F-1b) | Docker or a broker: approval |
| G4 (E9) | CI on Boot 4.2.1 | A push: approval |
| G5 | Real Gemini call through the migrated `RestTemplateBuilder` (timeouts) | An external call: approval |
| G6 | Angular UI against 4.2.1 (dev proxy, OpenAPI 3.1 document) | Manual run |
| G7 | C-G (TRACE 400 → 401) | Owner decision (D4) |

**Carried over from M0, unchanged by M2:** JOB-1..JOB-4 and SEC-1/SEC-2 (see `phase-3-m0.md`).

**README files** still describe Spring Boot 3.2.4. They describe the production baseline and are updated only when a migration is approved for merge.
