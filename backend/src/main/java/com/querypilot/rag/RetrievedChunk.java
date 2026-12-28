package com.querypilot.rag;

/** A chunk selected for a question, with its cosine similarity to that question. */
public record RetrievedChunk(KnowledgeChunk chunk, double score) {
}
