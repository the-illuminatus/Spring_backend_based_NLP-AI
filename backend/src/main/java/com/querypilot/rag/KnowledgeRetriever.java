package com.querypilot.rag;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * Finds the knowledge closest in meaning to a question: exact cosine similarity over vectors held in
 * memory. The corpus is embedded on the first question, not at startup, so the application starts
 * without Gemini; a failed attempt is not remembered and the next question tries again.
 */
@Component
@ConditionalOnProperty(prefix = "querypilot.rag", name = "enabled", havingValue = "true")
public class KnowledgeRetriever {

    static final int MAX_RULES = 3;
    static final int MAX_EXAMPLES = 1;

    private static final Logger log = LoggerFactory.getLogger(KnowledgeRetriever.class);

    private final KnowledgeCorpus corpus;
    private final GeminiEmbeddingClient embeddingClient;

    /** Vectors in corpus order; {@code null} until the corpus has been embedded successfully. */
    private volatile List<float[]> corpusVectors;

    public KnowledgeRetriever(KnowledgeCorpus corpus, GeminiEmbeddingClient embeddingClient) {
        this.corpus = corpus;
        this.embeddingClient = embeddingClient;
    }

    /** Up to three rules (best first), then at most one SQL example. Empty only if the corpus is empty. */
    public List<RetrievedChunk> retrieve(String question) {
        if (corpus.chunks().isEmpty()) {
            return List.of();
        }
        List<RetrievedChunk> scored = score(question);
        List<RetrievedChunk> rules = best(scored, KnowledgeType.RULE, MAX_RULES);
        List<RetrievedChunk> selected = new ArrayList<>(rules);
        best(scored, KnowledgeType.SQL_EXAMPLE, MAX_EXAMPLES).stream()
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

    /** Every chunk with its score, best first. */
    List<RetrievedChunk> score(String question) {
        List<float[]> vectors = corpusVectors();
        float[] query = embeddingClient.embedQuery(question);
        List<RetrievedChunk> scored = new ArrayList<>();
        for (int i = 0; i < vectors.size(); i++) {
            scored.add(new RetrievedChunk(corpus.chunks().get(i), cosine(query, vectors.get(i))));
        }
        scored.sort(Comparator.comparingDouble(RetrievedChunk::score).reversed());
        return scored;
    }

    private static List<RetrievedChunk> best(List<RetrievedChunk> scored, KnowledgeType type, int limit) {
        return scored.stream().filter(candidate -> candidate.chunk().type() == type).limit(limit).toList();
    }

    private List<float[]> corpusVectors() {
        List<float[]> vectors = corpusVectors;
        if (vectors == null) {
            synchronized (this) {
                vectors = corpusVectors;
                if (vectors == null) {
                    vectors = embeddingClient.embedDocuments(corpus.chunks());
                    corpusVectors = vectors;
                    log.info("Embedded {} knowledge entries", vectors.size());
                }
            }
        }
        return vectors;
    }

    static double cosine(float[] a, float[] b) {
        double dot = 0;
        double normA = 0;
        double normB = 0;
        for (int i = 0; i < a.length; i++) {
            dot += (double) a[i] * b[i];
            normA += (double) a[i] * a[i];
            normB += (double) b[i] * b[i];
        }
        return dot / Math.sqrt(normA * normB);
    }
}
