# Phase 2 — event-driven NL2SQL (boundary scaffold)

**Status: boundary only.** This branch (`feature/phase2-event-driven-nl2sql`)
adds a single configuration switch and this document. No asynchronous
behaviour, message broker, or new endpoint exists yet.

`main` remains the stable **V1** baseline and is not modified by Phase 2.

---

## Two run modes

### V1 / baseline mode — implemented, the default

```
querypilot.messaging.enabled = false      (default)
QUERYPILOT_MESSAGING_ENABLED = false
```

What runs:

- Spring Boot backend + PostgreSQL
- The existing **synchronous** NL2SQL flow, unchanged:
  `POST /api/v1/query/generate` → `QueryService` → `PromptService` →
  `LLMClient` (Gemini) → `SQLValidator` → `QueryExecutionService` → PostgreSQL →
  `QueryHistoryService`
- The existing Angular frontend
- Query history, saved queries, CSV/Excel export, Swagger

What is **not** required or present:

- No Kafka, no RabbitMQ, no Spring Kafka, no Spring AMQP
- No message-broker connection of any kind
- No Docker broker containers
- No asynchronous query jobs, workers, event publishers, or consumers

This is the mode every current test runs in, and the mode the application
starts in with no extra configuration.

### Enhanced / Phase 2 mode — NOT implemented yet

```
querypilot.messaging.enabled = true
QUERYPILOT_MESSAGING_ENABLED = true
```

Setting the flag today has **no effect** — nothing reads it yet.

When Phase 2 is built, in later approved steps, this mode will *additively*
introduce (V1 stays exactly as above):

| Planned (not implemented) | Purpose |
|---|---|
| `POST /api/v1/queries`, `GET /api/v1/queries/{id}`, `GET /api/v1/queries/{id}/stream` | Asynchronous query job API, separate from the V1 endpoint |
| Asynchronous query jobs + worker | Runs the **existing** `QueryService` pipeline off the request thread — no re-implementation of prompt/LLM/validation/execution |
| RabbitMQ | Command / task dispatch (work queue, acknowledgement, retry, dead-letter) |
| Kafka (KRaft mode) | Query-lifecycle event stream (`requested` / `started` / `completed` / `failed`), independent consumers |
| SSE | Live query status to the frontend |
| Local Docker Compose stack | PostgreSQL + RabbitMQ + Kafka + optional Kafka UI — all local, open-source, zero-cost |

The existing synchronous endpoint `POST /api/v1/query/generate` will keep
working, unchanged, even after all of the above is implemented. The Angular
frontend will never be forced to depend on RabbitMQ or Kafka.

---

## Invariants that hold in both modes

1. **`main` is the stable V1 baseline** and is never modified by Phase 2 work.
2. **Every generated SQL statement passes through `SQLValidator` before
   execution.** No architecture path may be `LLM → PostgreSQL`.
3. Phase 2 is **additive**. It does not replace the synchronous architecture,
   and it does not route the V1 endpoint through any new abstraction.
4. Phase 2 infrastructure is **optional and local**. V1 requires no broker; the
   Phase 2 components will be gated behind `querypilot.messaging.enabled` with
   `@ConditionalOnProperty`, so they are never loaded (and never attempt a
   connection) in baseline mode.

---

## This step changed only

| File | Change |
|---|---|
| `backend/src/main/java/com/querypilot/config/MessagingProperties.java` | New. `@ConfigurationProperties("querypilot.messaging")` with a single `enabled` flag (default `false`). |
| `backend/src/main/resources/application.yml` | New `querypilot.messaging.enabled: ${QUERYPILOT_MESSAGING_ENABLED:false}` entry. |
| `docs/architecture/phase-2.md` | This document. |
| `README.md`, `backend/README.md` | Pointer to this document + the new environment variable. |
| tests | `MessagingPropertiesTest`, `MessagingPropertiesBindingTest`. |

No V1 NL2SQL core file was touched. No dependency was added.
