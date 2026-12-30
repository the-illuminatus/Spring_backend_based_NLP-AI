package com.querypilot.rag;

import java.util.List;

/**
 * Searchable knowledge: which entries are closest in meaning to a question. How many entries of each
 * type a prompt gets, and which are left out, is decided by {@link KnowledgeRetriever}, not here.
 */
public interface KnowledgeIndex {

    /**
     * Gets the index ready to search. Called before the question is embedded, so an empty or
     * unavailable index costs no embedding call.
     *
     * @return {@code false} if there is no knowledge to search
     * @throws RuntimeException if the index cannot be used now; a later call tries again
     */
    boolean prepare();

    /** At most {@code limit} entries of one type with their cosine similarity to the question, best first. */
    List<RetrievedChunk> nearest(float[] questionVector, KnowledgeType type, int limit);
}
