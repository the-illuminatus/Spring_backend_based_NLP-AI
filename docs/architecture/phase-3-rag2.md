# Phase 3 / RAG-2: knowledge vectors in PostgreSQL

By default, RAG embeds the knowledge corpus again after every restart. RAG-2 can keep the vectors in
PostgreSQL with pgvector instead. What is retrieved, and how it is selected, does not change (see
[`phase-3-rag1.md`](phase-3-rag1.md)).

**Status:** implemented and tested on PostgreSQL 17.12 with pgvector 0.8.7. The integration tests run only
on request, not in CI.

## Source of truth

`rag/knowledge.yml` in Git. The database holds only vectors, never knowledge text, and every row can be
created again. There is no admin API.

```
knowledge.yml ─► KnowledgeCorpus ─► KnowledgeIndex ─► KnowledgeRetriever (selection, unchanged)
                                     ├─ InMemoryKnowledgeIndex   store=classpath (default)
                                     └─ PgKnowledgeIndex         store=postgres ─► querypilot_rag
```

## Stored vectors

Table `knowledge_embedding`, primary key `(profile, embed_hash)`:

- **`embed_hash`:** SHA-256 of the exact text sent to Gemini. A changed entry has a new hash, so it is
  embedded again.
- **`profile`:** model and dimensions, `gemini-embedding-2:768`. Vectors of different models never mix.

Before each preview that uses knowledge, the application looks for entries without a vector, embeds only
those, and saves them in one statement. No connection is held during the Gemini call. Several instances
that start together may embed the same entries, but each row is stored once.

## Search

Exact cosine similarity, without a vector index. Each search names the hashes of the current corpus, so
rows of old entries are ignored. Equal scores keep corpus order. If a vector is missing during the search,
the request fails instead of returning a poorer result.

pgvector calculates with less precision than Java, so scores can differ slightly from the in-memory index.
For the 11 recorded questions the entries and their order are the same, and scores differ by less than
0.000001.

## Separation from the operational database

- The connection pool is private to `PgKnowledgeIndex` and is not a Spring bean. Spring Boot creates the
  operational `DataSource` only if no other one exists.
- The pool uses the driver's data source class, not a JDBC URL. With a URL, Hikari would change the login
  timeout of the whole JVM, including the operational pool.
- The application does not start if the knowledge URL has the same **database name** as
  `spring.datasource.url`, even on another server.

The pool has at most 3 connections and opens the first one when it is needed. Idle connections are closed
after a short time.

## Failures

| Situation | Result |
|---|---|
| Database down, login refused, table or extension missing | Preview with knowledge: 503. The log names the cause |
| The same, preview without knowledge | Works |
| Gemini fails | 502, as before |
| Invalid settings | The application does not start |

There is no fallback to the in-memory index. The database is checked before the question is embedded.

## Setup

The application never creates the database or the table. Use PostgreSQL 15 or later with pgvector, and run
the scripts in `backend/db/rag` with `psql`:

1. `01-create-database-and-roles.sql` as an administrator. It needs two passwords as `psql` variables.
2. `V1__knowledge_embedding.sql` as `qp_rag_owner`, in `querypilot_rag`.

| Variable | Value |
|---|---|
| `QUERYPILOT_RAG_ENABLED` | `true` |
| `QUERYPILOT_RAG_STORE` | `postgres` |
| `QUERYPILOT_RAG_POSTGRES_URL` | `jdbc:postgresql://<host>:<port>/querypilot_rag`, without user or password |
| `QUERYPILOT_RAG_POSTGRES_USERNAME` | `qp_rag_app` |
| `QUERYPILOT_RAG_POSTGRES_PASSWORD` | its password |

## Integration tests

`PgKnowledgeIndexPostgresTest` and `RagPreviewPostgresApiTest` need a **test** database set up with the two
scripts. They use recorded vectors, so they never call Gemini, and they delete only their own rows. Without
`RAG_PG_URL` they are skipped.

| Variable | Value |
|---|---|
| `RAG_PG_URL` | `jdbc:postgresql://<host>:<port>/querypilot_rag` |
| `RAG_PG_APP_PASSWORD` | password of `qp_rag_app` |
| `RAG_PG_OWNER_PASSWORD` | password of `qp_rag_owner` |

```
mvn test -Dtest=PgKnowledgeIndexPostgresTest,RagPreviewPostgresApiTest
```

## Limits

- H2 cannot run this SQL, so the normal test run does not check it.
- With 15 entries the benefit is persistence, not speed.
- Rows of old entries are not deleted. The application may not delete; the owner can.
- If Gemini changes a model without renaming it, the owner must empty the table.
- Embedding dimensions are fixed at 768.
