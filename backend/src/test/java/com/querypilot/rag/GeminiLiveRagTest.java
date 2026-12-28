package com.querypilot.rag;

import com.querypilot.config.GeminiConfig;
import com.querypilot.config.RagProperties;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.boot.restclient.RestTemplateBuilder;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * OPT-IN: calls the real Gemini API, so it is skipped unless {@code RAG_LIVE=record}. One batch request
 * embeds the corpus and the test questions and rewrites {@code recorded-embeddings.json}:
 * <pre>RAG_LIVE=record mvn test -Dtest=GeminiLiveRagTest</pre>
 */
class GeminiLiveRagTest {

    @Test
    @EnabledIfEnvironmentVariable(named = "RAG_LIVE", matches = "record")
    void recordVectors() throws Exception {
        GeminiConfig gemini = new GeminiConfig();
        gemini.setApiKey(System.getenv("GEMINI_API_KEY"));
        gemini.setEndpoint("https://generativelanguage.googleapis.com/v1beta/models");
        gemini.setTimeout(30_000);
        RagProperties rag = new RagProperties();

        List<String> texts = new ArrayList<>();
        new KnowledgeCorpus().chunks().forEach(chunk -> texts.add(GeminiEmbeddingClient.documentText(chunk)));
        RetrievalQuestions.EXPECTED_RULE.keySet().forEach(q -> texts.add(GeminiEmbeddingClient.queryText(q)));
        RetrievalQuestions.CONTROLS.forEach(q -> texts.add(GeminiEmbeddingClient.queryText(q)));

        List<float[]> vectors = new GeminiEmbeddingClient(gemini, rag, new RestTemplateBuilder()).embed(texts);

        assertThat(vectors).hasSameSizeAs(texts);
        Map<String, float[]> byText = new LinkedHashMap<>();
        for (int i = 0; i < texts.size(); i++) {
            byText.put(texts.get(i), vectors.get(i));
        }
        RecordedEmbeddings.write(Path.of("src/test/resources" + RecordedEmbeddings.RESOURCE), rag, byText);
    }
}
