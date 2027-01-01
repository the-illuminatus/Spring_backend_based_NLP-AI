-- RAG-2 knowledge store, script 2 of 2: the vectors of rag/knowledge.yml.
--
-- Run once with psql, as qp_rag_owner, in the database querypilot_rag. QueryPilot never runs it.
-- Every row can be created again from rag/knowledge.yml, so the table needs no backup.

\set ON_ERROR_STOP on

BEGIN;

CREATE TABLE public.knowledge_embedding (
    -- embedding model and dimensions, such as gemini-embedding-2:768
    profile     text        NOT NULL CHECK (btrim(profile) <> ''),
    -- SHA-256 of the exact embedded text
    embed_hash  text        NOT NULL CHECK (embed_hash ~ '^[0-9a-f]{64}$'),
    embedding   vector(768) NOT NULL,
    created_at  timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (profile, embed_hash)
);

-- No vector index: the search is exact, over the few entries of the current corpus.

REVOKE ALL ON public.knowledge_embedding FROM PUBLIC;
GRANT SELECT, INSERT ON public.knowledge_embedding TO qp_rag_app;

COMMIT;
