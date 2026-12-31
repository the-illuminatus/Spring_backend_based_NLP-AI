# ADR-001: Platform (Spring Boot) and AI framework (Spring AI)

| | |
|---|---|
| Status | **Part A (platform): APPROVED for M2 development and validation only** (owner, 2026-12-25). Implementation and isolated validation are complete, including RabbitMQ and Kafka together (AC-2) and the packaged jar and CI (AC-3, closed). The JOB-1 + M2 integration was validated and accepted on 2026-12-29 (see *Part A status update*). It was merged into the M2 branch on 2026-12-31 (PR #24). **M2 is not merged into `main` and is not approved for production deployment.**<br>**Part B (Spring AI): PROPOSED**, for project-owner review, and out of scope for M2. Its classifications below take effect only when Part B is accepted. Rows marked *owner decision* restate decisions already made on 2026-12-19. |
| Date | 2026-12-19; Part A status updated 2026-12-29 |
| Milestone | Phase 3 / M1, spike S1 (plan `PHASE3-PLAN-FINAL.md` §6.2: "Recorded as ADR-001") |
| Part A: platform | **Spring Boot 4.2.1** (from 3.2.4) |
| Part B: AI framework | **Spring AI 2.1.1**, behind our own `ModelGateway` interface; the existing Gemini client is kept |
| Proposed decision | **Part A: ACCEPTED WITH CONDITIONS. Part B: ACCEPTED WITH CONDITIONS.** The plan's S1 gate is **not fully met**: two of its five items are BLOCKED (see *Gate assessment*). |
| Scope | Records an architectural decision and its conditions. **It does not approve production integration or any change to the QueryPilot repository** (see *Scope of this decision*). |
| Spike code | `F:\NL2SQL full fledged\spikes\s1-platform-upgrade\` (throwaway, outside Git): `baseline/` (Boot 3.2.4 copy), `path-a/` (Boot 4.2.1 platform only + R-a), `path-a-ai/` (path-a + Spring AI) |

**Classification key:**

| Class | Meaning |
|---|---|
| ACCEPTED | Decided; the evidence supports it in full. |
| ACCEPTED WITH CONDITIONS | Decided, provided the listed conditions are met. |
| DEFERRED | Deliberately postponed to a named milestone. |
| BLOCKED | Could not be checked: a missing prerequisite (Docker, Ollama, driver). |
| NOT VERIFIED | Not checked, by scope or by choice. No claim is made. |

## Context

- **Current platform:** the repository runs Spring Boot 3.2.4 on Java 21. Boot 3.2 is fully end-of-life [VERIFIED, `api.spring.io` generations]:
  - open-source support ended 2024-12-31;
  - commercial support ended 2025-12-31.
- **Spring AI** 2.x requires Boot 4.x, and the 2.1.x line requires Boot 4.2.x (official Spring AI documentation).
- **Plan §6.2 procedure:** try Path A (Boot 4.x + Spring AI 2.x), then B (Boot 3.5 + Spring AI 1.1), then C (stay on 3.2.4, no Spring AI).
- **Owner decisions recorded in `PLATFORM-UPGRADE-REASSESSMENT.md` §0:**
  - D-S1-1: Option C of the reassessment, in which the platform upgrade and Spring AI adoption are **two separate decisions**.
  - D-S1-2: Boot 3.5 dropped (plan Path B is not evaluated).
  - D-S1-3: Boot 4.2.1 is the platform target.
  - D-S1-4: Spring AI 2.1.1 is the AI framework target.
  - D-S1-5: platform first, keeping the Gemini `RestTemplate` client.
  - D-S1-7: Spring AI sits behind our own interface.
  - D-S1-8: if the migration fails, stay on 3.2.4.
- **Support windows [VERIFIED]:** Boot 4.2.x and Spring AI 2.1.x both have free support until **2027-12-31**.

## Part A: Platform (Spring Boot 4.2.1)

### What was done

A full copy of the backend (`baseline/`, 165 files, checksummed) was migrated in `path-a/`. The changes are in `path-a/MIGRATION-LOG.md`:

| Group | Changes |
|---|---|
| POM | **P1–P9:**<br>- parent 4.2.1<br>- `starter-webmvc`<br>- `starter-kafka`<br>- `starter-rabbitmq`: in Boot 4.2.1, `starter-amqp` contains no RabbitMQ classes<br>- `spring-boot-jackson2` (keeps the Jackson 2 `ObjectMapper`)<br>- `spring-boot-restclient`<br>- springdoc 3.3.0<br>- `webmvc-test`<br>- `security-test`: without it, `@WithMockUser` does not reach MockMvc and 5 tests got 401 |
| Main code | **M1–M6:**<br>- moved auto-configuration packages (RabbitMQ, Kafka), including the two `spring.autoconfigure.exclude` strings in `application.yml`, which the compiler cannot check<br>- `RestTemplateBuilder` package and method renames<br>- Security 7 `DaoAuthenticationProvider` constructor |
| Tests | **T1–T4: 17 changed lines (34 diff lines), imports and annotations only:** `@MockBean`→`@MockitoBean`, two moved packages. Accepted by the owner. **No assertion or expected behaviour changed.** |
| Configuration | R-a (below) |

### Evidence

| ID | Item | Class | Evidence |
|---|---|---|---|
| A-1 | Dependency resolution: Framework 7.1.1 throughout; all Boot artifacts 4.2.1; Hibernate 7.4.18; Jackson 3.1.9 and Jackson 2 (2.21.9) side by side, as intended | **ACCEPTED** | `S1-P-RESULTS.md` V1 |
| A-2 | Existing tests: **78/78** after migration. **80/80** with R-a's 2 new tests. The baseline ran 78/78 on 3.2.4. | **ACCEPTED** | V3; `F1-INVESTIGATION.md` T4 |
| A-3 | Startup in all four messaging/event switch combinations, no brokers running: 401 as on the baseline | **ACCEPTED** (startup part) | V4a–d |
| A-4 | Swagger/OpenAPI: same 20 operations and 38 schemas; no operation differs. **F-2:** the document is now OpenAPI 3.1.0 (was 3.0.1), and 8 schemas now show constraints the code already enforced. | **ACCEPTED** (F-2 is a documentation-format change) | V8, F-2 |
| A-5 | **V5:** V1 synchronous query on PostgreSQL (`querypilot_s1`) with live Gemini (`gemini-3.5-flash-lite`). 200, valid SQL and rows; history written. | **ACCEPTED** (one sample) | `V5-V6-PLAN.md` results |
| A-6 | **V6:** in-process query job on PostgreSQL. 202 → PENDING → RUNNING → COMPLETED. The atomic claim `UPDATE ... WHERE status=?` ran on Hibernate 7.4.18 (with a table alias; same meaning as in M0). 2 Gemini calls in total for V5 and V6. | **ACCEPTED** (one sample) | same |
| A-7 | **R-a:** `spring.kafka.admin.properties.metadata.recovery.strategy: none` removes the startup log flood (F-1: ~66,000 lines and 20 MB per start while Kafka is down, from kafka-clients 4.4 rebootstrap). T1, T2 and T4 PASS; T3 PASS for log growth. | **ACCEPTED WITH CONDITIONS: PROVISIONAL** *(owner decision)* | `F1-INVESTIGATION.md` §5–6 |
| A-8 | R-a with a real broker (T5 recovery, T6 normal operation) | **BLOCKED** (Docker) | same |
| A-9 | T3 CPU cost of the residual rebootstrap logging | **NOT VERIFIED.** The measurement was invalid (it sampled the wrapper process, not the JVM). | same |
| A-10 | **F-1b:** with Kafka down, the Kafka 4.4 lifecycle consumer logs `Rebootstrapping` ~1.3 times a second (~3.6 MB/hour). Whether the baseline did the same is unknown. | **DEFERRED to M2** *(owner decision)*. R-b not implemented; consumer configuration unchanged. | same |
| A-11 | RabbitMQ job end to end (V7); broker halves of V4b/V4c | **BLOCKED** (Docker) | `S1-P-RESULTS.md` |
| A-12 | HTTP responses byte-identical (Boot 4 writes MVC responses with Jackson 3; the 78 tests check fields, not bytes) | **NOT VERIFIED.** Plan M2 contract snapshot tests. | `S1-P-RESULTS.md` *Not verified* |
| A-13 | Performance. Startup is about the same (e.g. V4a 7.96 s against 6.75 s on the baseline; single samples). V5 latency (10.9 s) cannot be compared with M0 (2.6 s), because Gemini latency varies. | **NOT VERIFIED** | V4, V5 notes |
| A-14 | Deprecations kept by decision D-S1-5:<br>- `RestTemplate` / `RestTemplateBuilder` (Gemini client)<br>- `Jackson2JsonMessageConverter`<br>- plus a compiler note that `GlobalExceptionHandler` "uses or overrides a deprecated API". The note appears on 4.2.1 and not on the baseline. It is **not listed** in `MIGRATION-LOG.md`, and the API concerned is **NOT VERIFIED**. | **DEFERRED** (M2 or the module that replaces them) | `MIGRATION-LOG.md`; `evidence/path-a-compile-3.txt` |

### Part A decision

**Spring Boot 4.2.1 is the target platform for Phase 3: ACCEPTED WITH CONDITIONS.** Boot 3.2.4 is unsupported, and every gate item that could run passed. The conditions:

| # | Condition |
|---|---|
| A-C1 | **The RabbitMQ end-to-end job (V7) and the broker halves of V4b/V4c must pass on Boot 4.2.1 before the migrated code replaces 3.2.4.** These are plan §6.2 gate items and are BLOCKED today. If they fail, the Part A decision is reopened; under D-S1-8 the fallback is to stay on Boot 3.2.4. |
| A-C2 | **R-a stays PROVISIONAL** until T5 and T6 pass against a real Kafka broker. Its configuration key must be in place wherever Kafka events can be switched on. Do not claim broker recovery is validated before then. |
| A-C3 | **F-1b is investigated in M2,** with a Boot 3.2.4 baseline soak comparison and real-broker recovery tests, before any consumer setting (R-b) changes. |
| A-C4 | **M2 adds contract snapshot tests on the old version first** (plan M2), to close A-12 before migrating. |
| A-C5 | **Carry over the migration notes unchanged:**<br>- the `starter-rabbitmq` and `security-test` modules;<br>- the auto-configuration exclude strings, still guarded by `MessagingDisabledContextTest`;<br>- the 17 test-import lines.<br>Re-run the full suite. |
| A-C6 | **`querypilot_s1` is kept** until you decide otherwise. This ADR does not authorise dropping it. |

### Part A status update (2026-12-29)

The rest of this ADR is kept as written on 2026-12-19. For Part A, this section replaces its older BLOCKED, DEFERRED and NOT VERIFIED statuses for the items listed here.

- **Implementation:** complete on branch `feature/phase3-m2-platform-migration`, commit `2390c0a`. The branch was pushed to GitHub on 2026-12-29. Since 2026-12-31 it includes the JOB-1 fix (PR #24, merge commit `adcbe82`). It is not merged into `main` or deployed. The production baseline remains Boot 3.2.4.
- **Tests:** 188 passed, 0 failed, 0 skipped.
- **Isolated validation:** E6 (Hibernate 7.4.18 on a disposable 6.4.4 schema, PostgreSQL 17.10), E7 (real RabbitMQ), E8 (real Kafka) and AC-2 (both brokers together). Details and limits are in `docs/architecture/phase-3-m2.md` on that branch.
- **AC-2, passed on 2026-12-29:** RabbitMQ 3.13.7 and Kafka 3.8.0 ran together with `messaging.enabled=true` and Kafka on by the application's default.
  - **Checks:** Boot 4.2.1 passed 42 of 42 (`dev` profile) and 20 of 20 (`prod` profile). The Boot 3.2.4 control passed 41 of 41. No functional regression was found.
  - **Load:** 120 jobs, 20 synchronous queries and 6,000 additional Kafka events. The whole `dev` run had 137 jobs and 409 events, with no loss and no duplicates.
  - **Recovery:** the application recovered from a RabbitMQ restart, a Kafka stop (54 s) and a Kafka kill (45 s) without being restarted, and no accepted job or event was lost.
  - **Takeover:** 4.2.1 took over the Kafka consumer group from 3.2.4 without replaying events.
  - **Limits:** JOB-1 was not triggered. The M2 version tested here did not contain the fix; M2 contains it since 2026-12-31 (PR #24). On both versions, jobs submitted while RabbitMQ is unavailable fail immediately, and events that wait longer than 120 s in a Kafka outage are lost. A RabbitMQ crash, clusters, TLS and the packaged jar were not tested. Timings were single laptop measurements.
- **AC-3, closed on 2026-12-29:** the packaged jar and CI, both on commit `74dd758f0b33b0e2868289b8aacf6b4e0a2cbe70`. This is separate from AC-2: AC-2 tested real brokers from compiled classes, and AC-3 tested the packaged jar without brokers.
  - **CI:** the test suite passed on GitHub (run 52448993869).
  - **Build:** 188 tests, 0 failures, 24 skipped. The jar is 110 MB and contains Spring Boot 4.2.1.
  - **Runtime:** on a new PostgreSQL 17.10 database, `prod` refused the empty database, `dev` created the schema, and `prod` then validated it without changing it. The application stopped cleanly.
  - **Limits:** the 24 skipped tests are the PostgreSQL contract tests, which need a local database and last passed locally. The jar was not run against real brokers, the real schemas or a real model.
  - **Follow-up, not blocking:** an unknown URL returns 500 instead of 404. The handler is identical in M0, so this predates M2 (inferred).
  - **Evidence:** `spikes/m2-implementation/evidence/ac3-packaged-jar/00-INDEX.md` (outside the repository).
- **JOB-1 + M2 integration, accepted on 2026-12-29:** commit `ac45f3819eea201f65d1dd9808a25a8e8632655d` on branch `integration/job1-m2-boot421`. PostgreSQL, RabbitMQ and Kafka were validated locally with real servers, the last two with the packaged jar. Separately, GitHub CI (`backend-ci`, `mvn test`) passed on commit `adaa149b7d7de243bc99b2bad6b513f866d764a3` of this branch ([run 52492600022](https://github.com/the-illuminatus/Spring_backend_based_NLP-AI/actions/runs/52492600022)); it did not repeat the local server tests. Results, limits and two accepted follow-ups are in `docs/architecture/phase-3-m2.md` on that branch.
- **Merge into M2, 2026-12-31:** [PR #24](https://github.com/the-illuminatus/Spring_backend_based_NLP-AI/pull/24), merge commit `adcbe82217a28f8afcd435ca5a0765a7acb69200`, which brings in the JOB-1 fix `65703a0`. GitHub CI passed on the merge commit ([run 52906407192](https://github.com/the-illuminatus/Spring_backend_based_NLP-AI/actions/runs/52906407192)).
- **Recorded after the merge, from reading the code and not tested:** E1, a database outage can leave a job `RUNNING`; and E2, old and new versions must not consume the same RabbitMQ queue at the same time. Details are in `docs/architecture/phase-3-m2.md`, *Risks recorded after the merge*.
- **Regression found and fixed:** KAFKA-1 (events lost during short outages) needed the same `none` setting on the producer.

| # | Status | Basis |
|---|---|---|
| A-C1 | **MET for single-node brokers** | V7 and the V4b broker half (RabbitMQ on, Kafka off) passed in E7. The V4c broker half (**both brokers on**) passed in AC-2. |
| A-C2 | **MET for a single broker** | T5 and T6 passed in E8, so R-a is no longer provisional for that setup. Several brokers were not tested. |
| A-C3 | **LARGELY MET** | E8 compared both versions: 4.2.1 logs about one consumer reconnect per second during an outage; 3.2.4 logs none. Recovery works. No long soak was run, and the consumer configuration is unchanged. |
| A-C4 | **MET** | Contract tests were captured on 3.2.4 first and pass on 4.2.1, with documented differences. |
| A-C5 | **MET** | The migration notes were carried over and the full suite was re-run. |
| A-C6 | **IN FORCE** | `querypilot_s1` is kept. |

**Required before the merge into M2:**
- the JOB-1 fix integrated with M2 and tested on Boot 4.2.1: **done on 2026-12-29.** The merge followed on 2026-12-31 (PR #24).

Production deployment is a separate decision. **Required before deployment:** compatibility with the real schemas (gate G1 in `docs/architecture/phase-3-m2.md`). The deployment must also follow restriction E2: stop all old instances before starting new ones, and the reverse in a rollback. Gemini timeout behaviour (G5) and Angular compatibility (G6) are follow-up validation before production readiness, not conditions for M2 acceptance. The security issues SEC-1 and SEC-2 also remain open. Neither AC-3 nor the accepted integration makes M2 production-ready.

## Part B: AI framework (Spring AI 2.1.1)

### What was done

`path-a-ai/` is a copy of `path-a/`. The diff is **additive only**: no existing line of `path-a` is removed or modified (`evidence/path-a-ai-vs-path-a.after-C1.diff`).

- **Dependencies:**
  - `spring-ai-bom` 2.1.1 (import), plus `spring-ai-client-chat` and `spring-ai-ollama`.
  - No Boot starters and no Spring AI auto-configuration; beans are created explicitly.
  - About 20 transitive artifacts (~7 MB); Framework 7.1.1 throughout; Jackson unchanged.
- **`ModelGateway`** (package `com.querypilot.ai.gateway`): our interface. It has text, structured (`Class<T>`) and tool-calling methods, and our own error kinds: `MODEL_UNAVAILABLE`, `INVALID_OUTPUT`, `TOOL_LIMIT_EXCEEDED`, `UNSUPPORTED`. **No Spring AI type appears in its signatures.**
- **Implementations:**
  - `SpringAiOllamaModelGateway`: `ChatClient` over `OllamaChatModel`, retries off.
  - `LegacyLlmClientModelGateway`: the existing `LLMClient` / `GeminiClient`, text only.
- **Off by default:** `querypilot.ai.gateway=spring-ai-ollama` switches it on. No application service calls it. LangGraph4j, RAG, retrieval, SQL guardrails and services are untouched.
- **Tests:** 11 new. The model is stubbed by `FakeOllamaServer`, an in-process HTTP server that imitates Ollama's `/api/chat` from its documentation.

### Evidence

| ID | Item | Class | Evidence (`spikes/s1-platform-upgrade/`) |
|---|---|---|---|
| B-1 | All tests **91/91** (80 existing **unchanged** + 11 new); re-run after C-1: 91/91 | **ACCEPTED** *(owner decision: stubbed scope)* | `S1-AI-RESULTS.md` AI-3/4, §7 |
| B-2 | Startup in the four combinations with Spring AI on the classpath: still Tomcat (servlet); 401 unchanged; OpenAPI **identical** to path-a (before and after C-1) | **ACCEPTED** | AI-5/6, §7 |
| B-3 | Gateway off by default; enabling it does not contact Ollama at startup; a missing model name fails at startup (the model is chosen by S4) | **ACCEPTED** | AI-7 |
| B-4 | `ChatClient` text call (stub) | **ACCEPTED** for the client side | AI-8 |
| B-5 | Structured output (stub): native Ollama `format` with a JSON schema generated from the record; typed record returned; invalid JSON → `INVALID_OUTPUT` after one call | **ACCEPTED** for the client side | AI-9 |
| B-6 | Tool calling (stub): our handler runs; the result is sent back as a `tool` message | **ACCEPTED** for the client side | AI-10 |
| B-7 | Model-call observability (stub, in-memory): `gen_ai.client.operation` with operation, system, request/response model, finish reasons and token usage; plus `spring.ai.chat.client` and `spring.ai.advisor` | **ACCEPTED** for the client side | AI-12 |
| B-8 | Error mapping: HTTP 503 → `MODEL_UNAVAILABLE`, one attempt | **ACCEPTED** for the client side | AI-13 |
| B-9 | Existing Gemini implementation kept, and available behind `ModelGateway` for comparison (adapter unit-tested with a stub `LLMClient`) | **ACCEPTED** | AI-14 |
| B-10 | **C-1** duplicate OpenAPI annotation classes (Spring AI's `swagger-annotations-jakarta` 2.2.38 against springdoc's 3.0.0): **resolved by an exclusion**.<br>- Duplicates 61 → 0.<br>- All 37 annotation members victools uses exist in 3.0.0.<br>- Spring AI schema output byte-identical before and after.<br>- 91/91 tests; OpenAPI identical. | **ACCEPTED WITH CONDITIONS** (B-C4) | §7, `evidence/C1/` |
| B-11 | **C-2: the tool-call limit is hidden by `ChatClient`.** `ToolCallingAdvisor` swallows `ToolCallLimitExceededException` and returns the limit message as an ordinary answer (finish reason `toolCallLimitExceeded`). The gateway detects it and raises `TOOL_LIMIT_EXCEEDED`. | **ACCEPTED WITH CONDITIONS** (B-C3) | AI-11, C-2 |
| B-12 | **C-3:** the generated schema marks every field `required`, with `additionalProperties:false`; `clarifyingQuestion` must always be a string. `@Schema(requiredMode=NOT_REQUIRED, nullable=true)` makes a field optional and nullable in the schema (probe only). | **NOT VERIFIED** with real models (V9 / S4) | C-3, `evidence/C1/schema-probe-*.txt` |
| B-13 | **C-4:** the gateway calls `toolCallbacks(...)`, which is deprecated for removal in 2.1.1 (all overloads). This corrects an earlier claim that the varargs form avoided the warning. The non-deprecated `tools(Object...)` was not tested. | **ACCEPTED WITH CONDITIONS** (B-C5) | C-4 |
| B-14 | **V9: a live Ollama `ChatClient` call returns a typed record** (plan §6.2 gate item) | **BLOCKED** (Ollama not installed; GPU driver 462.30 < 550; Q6) | AI-15 |
| B-15 | Gemini through Spring AI | **NOT VERIFIED** (not run; out of scope; no Google module added; no live calls approved) | AI-16 |
| B-16 | Live Gemini through `LegacyLlmClientModelGateway` | **NOT VERIFIED** (not run). The same `GeminiClient` passed V5/V6 directly. | — |
| B-17 | Streaming | **NOT VERIFIED** (not run; the plan's pipeline does not stream; HTTP connector for WebFlux unknown) | AI-17 |
| B-18 | Export of observations to an external tracing backend (OTel/Jaeger), and parenting under the job's trace | **DEFERRED to M4**; **NOT VERIFIED** | AI-18 |
| B-19 | Per-call timeout configuration (plan: `min(60 s, time left)`); Spring AI's default retry behaviour | **NOT VERIFIED** | `S1-AI-RESULTS.md` §5 |

**What the stubbed-model evidence is not.** It verifies the **client side only**:
- requests Spring AI sends;
- parsing of documented reply shapes;
- the tool loop and its limit;
- observations.

It is **not live provider validation**. It does not show any of the following:
- that real Ollama accepts these requests, or that a real model returns schema-valid JSON at the plan's ≥95% target;
- sensible tool use;
- latency or memory;
- anything about Gemini through Spring AI.

### Part B decision

**Spring AI 2.1.1 is the AI framework for the local-model (Ollama) path, used only behind `ModelGateway`: ACCEPTED WITH CONDITIONS.** The existing Gemini client stays as it is.

The basis: on the client side, Spring AI supplies schema-driven structured output and `gen_ai.*` observations, both of which would otherwise be hand-written. Its rough edges (C-1, C-2, C-4) are contained behind our interface.

| # | Condition |
|---|---|
| B-C1 | **V9 must pass before any production use:** a live Ollama call through `ModelGateway` returns a typed record. It also needs the S4 model choice and a measured valid-JSON rate. If Ollama rejects Spring AI's `format`/`tools` requests, or the rate misses the target, see the *Fallback trigger*. |
| B-C2 | **Spring AI types stay inside the gateway implementation** (D-S1-7). Application services, LangGraph4j nodes, retrieval and guardrails depend only on `ModelGateway`. |
| B-C3 | **The C-2 safeguard is mandatory:** tool-calling results are always read as a full `ChatResponse`, and the `toolCallLimitExceeded` finish reason is mapped to an error, never returned as model output. A regression test for this is kept. |
| B-C4 | **Keep the C-1 exclusion** of `swagger-annotations-jakarta`. Repeat the duplicate-class scan and the schema probe whenever Spring AI, springdoc or victools versions change. |
| B-C5 | **Replace the deprecated `toolCallbacks(...)` call (C-4)** with the supported API, verified by the tool tests, before adoption. |
| B-C6 | **One attempt per model call** (retries off), and a per-call timeout derived from the remaining budget. The timeout is to be implemented and tested (B-19). |
| B-C7 | **The Gemini `GeminiClient` path is kept unchanged** for V1. Any move of Gemini to Spring AI is a separate decision with its own evidence and approved live calls. |
| B-C8 | **No Spring AI starters or auto-configuration** unless a later decision adopts them. Beans stay explicit and off by default. |

## Gate assessment (plan §6.2, Path A)

| Gate item | Result |
|---|---|
| All existing tests pass | **PASS:** 80/80 on 4.2.1; 91/91 with Spring AI |
| App starts in all four switch combinations | **PASS** (startup part; brokers not running) |
| V1 sync query, in-process job, RabbitMQ job complete | V1 **PASS**, in-process job **PASS**, RabbitMQ job **BLOCKED** |
| Swagger loads | **PASS** |
| `ChatClient` call to Ollama returns a typed record | **BLOCKED** (stub only: client side PASS) |

**Not every gate item could be checked: 3 PASS, 2 BLOCKED, 0 FAIL.** Path B was dropped by owner decision D-S1-2, so the plan's A→B→C fallback order does not apply. The blocked items are made conditions A-C1 and B-C1, not waived.

## Scope of this decision

- **This ADR records an architectural decision and its conditions. It does not authorise any change to the QueryPilot repository.**
- **The repository stays on Boot 3.2.4 with the existing Gemini client.** It is checksum-verified unchanged after this work (165/165 files), as are `baseline/` and `path-a/`.
- No dependency, code or configuration has been added to it.
- Migration happens in **M2**, which plan M2 lists as depending on this ADR, and needs your separate approval.
- Spring AI use starts only in the milestones that need it, also with separate approval.
- Until then, Boot 4.2.1 and Spring AI exist only in the throwaway spike copies.

## Consequences

**Positive:**
- A supported platform until 2027-12-31.
- One upgrade instead of two (Boot 3.5 was dropped).
- Native schema-based structured output and `gen_ai.*` model-call observations without our own code.
- The provider stays swappable behind `ModelGateway`.
- The Gemini V1 path is untouched.

**Negative / risks:**
- **Broker behaviour on 4.2.1 is unverified:**
  - RabbitMQ end to end;
  - R-a recovery;
  - F-1b.
- **The Jackson 2 / 3 coexistence** must be unwound in M2.
- **Deprecations** (`RestTemplate`, `Jackson2JsonMessageConverter`, `toolCallbacks`) need follow-up work.
- **Spring AI** adds about 20 artifacts, including `spring-webflux` (not used for serving).
- **Spring AI has sharp edges:**
  - C-2: the hidden tool limit;
  - C-1: a conflicting transitive dependency;
  - C-4: APIs still moving.
  These are contained by the gateway and the conditions above.
- **Live-model fitness is unknown** until V9 / S4.
- Project maintenance and support beyond 2027-12-31 were **not assessed**.

## Not verified (open)

| Item | Status |
|---|---|
| V7 RabbitMQ job; V4b/V4c broker halves; T5/T6 | BLOCKED (Docker) |
| V9 live Ollama typed record | BLOCKED (Ollama, GPU driver, Q6) |
| T3 CPU cost; F-1b baseline comparison | NOT VERIFIED; F-1b DEFERRED to M2 |
| HTTP response byte identity (Jackson 3) | NOT VERIFIED (M2 snapshots) |
| Gemini via Spring AI; live Gemini via the legacy adapter; streaming | NOT VERIFIED (not run) |
| Tracing export / trace parenting | DEFERRED to M4 |
| Per-call timeout; default retry behaviour | NOT VERIFIED |
| C-3 schema behaviour with real models | NOT VERIFIED (V9 / S4) |
| Replacement for deprecated `toolCallbacks` | NOT VERIFIED |
| Performance comparisons | NOT VERIFIED (single samples only) |

## Fallback triggers

- **Part A:** if V7 or the broker checks fail on 4.2.1 in a way that M2 cannot fix within its 2–4 days, reopen Part A. The fallback is to **stay on Boot 3.2.4** (D-S1-8) and take plan Path C for AI.
- **Part B:** replace `SpringAiOllamaModelGateway` with a hand-written `RestClient` implementation of `ModelGateway` if any of these happens:
  - V9 shows real Ollama rejecting Spring AI's `format` or `tools` requests;
  - the C-2 safeguard cannot be kept reliable across upgrades;
  - a Spring AI upgrade breaks the gateway at a cost of more than about a day.
  
  The interface means callers do not change.

## Evidence index (`F:\NL2SQL full fledged\spikes\s1-platform-upgrade\`)

| Document | Content |
|---|---|
| `PLATFORM-UPGRADE-REASSESSMENT.md` (rev 2; rev 1 in `evidence/`) | Support facts, options, decisions D-S1-1..8 |
| `S1-P-RESULTS.md` (original in `evidence/`) | Platform-only checks V1–V8, F-1, F-2 |
| `path-a/MIGRATION-LOG.md` | P1–P9, M1–M6, T1–T4 |
| `F1-INVESTIGATION.md` | F-1 cause, R-a, T1–T6, F-1b, owner decisions |
| `V5-V6-PLAN.md` | PostgreSQL and Gemini checks and results |
| `S1-AI-RESULTS.md` | Spring AI evaluation AI-1..18, C-1..C-4, stub limits, C-1 remediation (§7) |
| `evidence/` | Logs, dependency trees, diffs (`path-a-vs-baseline.diff`, `path-a-ai-vs-path-a.diff`, `path-a-ai-vs-path-a.after-C1.diff`), manifests, `C1/` |
