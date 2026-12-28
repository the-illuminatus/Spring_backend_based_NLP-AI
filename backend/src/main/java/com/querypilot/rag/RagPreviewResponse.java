package com.querypilot.rag;

import java.util.List;

/**
 * Result of a RAG preview. The SQL was generated and checked, never executed.
 *
 * @param sources         retrieved knowledge in prompt order; empty when {@code knowledgeUsed} is false
 * @param prompt          the prompt sent to the model, cut to a maximum length for this response only
 * @param promptTruncated whether {@code prompt} was cut
 * @param executed        always {@code false}
 */
public record RagPreviewResponse(String question, boolean knowledgeUsed, List<Source> sources,
                                 String prompt, boolean promptTruncated, String sql, Validation validation,
                                 Tokens tokens, Models models, boolean executed) {

    /** @param score cosine similarity to the question; comparable only within one embedding model */
    public record Source(String id, KnowledgeType type, String title, double score) {
    }

    /** @param message why the SQL was rejected; {@code null} if it passed */
    public record Validation(boolean passed, String message, String note) {
    }

    /** Generation tokens as reported by the provider; {@code null} where not reported. */
    public record Tokens(Integer prompt, Integer output, Integer total) {
    }

    /** @param embedding {@code null} when no knowledge was used, because nothing was embedded */
    public record Models(String generation, String embedding) {
    }
}
