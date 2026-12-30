package com.querypilot.rag;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;

/**
 * Selects the knowledge that goes into the prompt for a question: how many entries of each type, and
 * whether the SQL example fits. The search itself is done by the {@link KnowledgeIndex}.
 */
@Component
@ConditionalOnProperty(prefix = "querypilot.rag", name = "enabled", havingValue = "true")
public class KnowledgeRetriever {

    static final int MAX_RULES = 3;
    static final int MAX_EXAMPLES = 1;

    private final KnowledgeIndex index;
    private final GeminiEmbeddingClient embeddingClient;

    public KnowledgeRetriever(KnowledgeIndex index, GeminiEmbeddingClient embeddingClient) {
        this.index = index;
        this.embeddingClient = embeddingClient;
    }

    /** Up to three rules (best first), then at most one SQL example. Empty only if there is no knowledge. */
    public List<RetrievedChunk> retrieve(String question) {
        if (!index.prepare()) {
            return List.of();
        }
        float[] questionVector = embeddingClient.embedQuery(question);
        List<RetrievedChunk> rules = index.nearest(questionVector, KnowledgeType.RULE, MAX_RULES);
        List<RetrievedChunk> selected = new ArrayList<>(rules);
        index.nearest(questionVector, KnowledgeType.SQL_EXAMPLE, MAX_EXAMPLES).stream()
                .filter(example -> usesOnlyTablesOf(example, rules))
                .forEach(selected::add);
        return List.copyOf(selected);
    }

    /**
     * Whether every table an example uses is listed by a retrieved rule. If the best example does not
     * fit, none is used. An example's score alone does not show relevance: examples are worded like
     * questions, so an unrelated one can outscore the rule that is needed.
     * <p>
     * This is a weak, provisional filter. It compares tables, not meaning, so an unrelated example on
     * the same tables passes, and every example passes when {@code rule-user-email-link} is retrieved,
     * because that rule lists all tables. It can also drop a useful example. To be evaluated in RAG-3.
     */
    private static boolean usesOnlyTablesOf(RetrievedChunk example, List<RetrievedChunk> rules) {
        return example.chunk().tables().stream().allMatch(
                table -> rules.stream().anyMatch(rule -> rule.chunk().tables().contains(table)));
    }
}
