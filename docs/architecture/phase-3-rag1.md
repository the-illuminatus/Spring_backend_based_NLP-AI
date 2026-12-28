# Phase 3 / RAG-1: knowledge retrieval in a preview endpoint

`POST /api/v1/rag/preview` generates SQL for a question with or without retrieved business knowledge,
so the two can be compared. It never executes SQL and never writes query history. The traditional
flow (`/query/generate`, `/queries`, exports) is unchanged.

## Why

The schema does not show some facts a correct query needs. Example: `query_history.status` allows
`FAILED`, but the application only writes `SUCCESS` there; failures are in `query_job`.

## Flow

```
question ─► KnowledgeRetriever ─► PromptService.buildAugmentedPrompt ─► LLMClient ─► SQLValidator ─► response
             │  corpus vectors in memory      full schema + knowledge                  (reported, not thrown)
             └─ GeminiEmbeddingClient
useKnowledge=false ─► PromptService.buildPrompt (the unchanged traditional prompt) ─► LLMClient ─► …
```

## Design decisions

| Decision | Reason |
|---|---|
| Off by default (`QUERYPILOT_RAG_ENABLED=false`) | No RAG bean exists, so no endpoint and no embedding call |
| Corpus in `rag/knowledge.yml`: 10 rules, 5 SQL examples, one fact per entry | Short independent facts; there is nothing to split |
| Corpus embedded on first use, kept in memory | Startup does not depend on Gemini. A failure is retried by the next question |
| Up to 3 rules plus at most 1 example, chosen separately | Examples are worded like questions and usually outscore the rule that is needed |
| The best example is used only if the retrieved rules cover all its tables | A weak, provisional filter that needs no similarity threshold. It compares tables, not meaning: unrelated examples on the same tables pass, and all pass when `rule-user-email-link` (which lists every table) is retrieved. To be evaluated in RAG-3, including against using no examples |
| Separate `buildAugmentedPrompt` | The traditional prompt cannot change; `TraditionalPromptRegressionTest` pins its bytes |
| Safety rules (e.g. never use `users.password`) are fixed prompt text | They must not depend on retrieval |
| An embedding or model failure is a 502 | Falling back to the traditional prompt would make comparisons misleading |

The prompt's safety rules guide the model; they are **not** a security control. "Validation passed" means
only that the existing pattern checks passed. Executing RAG-generated SQL stays blocked by SEC-1 and SEC-2.

## Changing the corpus

Check the fact against the code and name the `source`. The recorded test vectors are keyed by the exact
embedded text, so after changing a title, text or question, record them again (one Gemini call):

```
RAG_LIVE=record mvn test -Dtest=GeminiLiveRagTest
```

`RAG_LIVE=compare mvn test -Dtest=GeminiLiveComparisonTest` runs both modes against the real API, reading
the schema from `querypilot_s1` in read-only sessions.
