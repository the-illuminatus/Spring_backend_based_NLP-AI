package com.querypilot.rag;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * The packaged {@link KnowledgeCorpus} searched by exact cosine similarity over vectors held in
 * memory. The corpus is embedded on first use, not at startup, so the application starts without
 * Gemini; a failed attempt is not remembered and the next question tries again.
 */
@Component
@ConditionalOnProperty(prefix = "querypilot.rag", name = "enabled", havingValue = "true")
@ConditionalOnProperty(prefix = "querypilot.rag", name = "store", havingValue = "classpath", matchIfMissing = true)
public class InMemoryKnowledgeIndex implements KnowledgeIndex {

    private static final Logger log = LoggerFactory.getLogger(InMemoryKnowledgeIndex.class);

    private final KnowledgeCorpus corpus;
    private final GeminiEmbeddingClient embeddingClient;

    /** Vectors in corpus order; {@code null} until the corpus has been embedded successfully. */
    private volatile List<float[]> corpusVectors;

    public InMemoryKnowledgeIndex(KnowledgeCorpus corpus, GeminiEmbeddingClient embeddingClient) {
        this.corpus = corpus;
        this.embeddingClient = embeddingClient;
    }

    @Override
    public boolean prepare() {
        if (corpus.chunks().isEmpty()) {
            return false;
        }
        corpusVectors();
        return true;
    }

    /** Entries with equal scores keep their corpus order. */
    @Override
    public List<RetrievedChunk> nearest(float[] questionVector, KnowledgeType type, int limit) {
        if (!prepare()) {
            return List.of();
        }
        List<float[]> vectors = corpusVectors();
        List<RetrievedChunk> scored = new ArrayList<>();
        for (int i = 0; i < vectors.size(); i++) {
            KnowledgeChunk chunk = corpus.chunks().get(i);
            if (chunk.type() == type) {
                scored.add(new RetrievedChunk(chunk, cosine(questionVector, vectors.get(i))));
            }
        }
        scored.sort(Comparator.comparingDouble(RetrievedChunk::score).reversed());
        return scored.stream().limit(limit).toList();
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
