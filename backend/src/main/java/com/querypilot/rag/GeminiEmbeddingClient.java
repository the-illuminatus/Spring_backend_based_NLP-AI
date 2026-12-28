package com.querypilot.rag;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.querypilot.config.GeminiConfig;
import com.querypilot.config.RagProperties;
import com.querypilot.constant.ApplicationConstants;
import com.querypilot.exception.LLMException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.restclient.RestTemplateBuilder;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.stereotype.Component;
import org.springframework.web.client.HttpStatusCodeException;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestTemplate;

import java.time.Duration;
import java.util.List;

/**
 * Turns text into vectors with the Gemini {@code batchEmbedContents} REST API. Separate from
 * {@link com.querypilot.client.LLMClient}, which generates text. Failures are {@link LLMException}s
 * with the same messages as {@code GeminiClient}, so the API answers 502 in the same way.
 * <p>
 * Specific to {@code gemini-embedding-2} (https://ai.google.dev/gemini-api/docs/embeddings):
 * <ul>
 *   <li>the task is stated in the text, not in a {@code taskType} field;</li>
 *   <li>several parts in one content are merged into ONE vector, so every text gets its own
 *       entry in {@code requests}.</li>
 * </ul>
 */
@Component
@ConditionalOnProperty(prefix = "querypilot.rag", name = "enabled", havingValue = "true")
public class GeminiEmbeddingClient {

    private static final Logger log = LoggerFactory.getLogger(GeminiEmbeddingClient.class);

    private static final String API_KEY_HEADER = "x-goog-api-key";

    private final GeminiConfig geminiConfig;
    private final RagProperties ragProperties;
    private final RestTemplate restTemplate;

    public GeminiEmbeddingClient(GeminiConfig geminiConfig, RagProperties ragProperties,
                                 RestTemplateBuilder restTemplateBuilder) {
        this.geminiConfig = geminiConfig;
        this.ragProperties = ragProperties;
        Duration timeout = Duration.ofMillis(geminiConfig.getTimeout());
        this.restTemplate = restTemplateBuilder.connectTimeout(timeout).readTimeout(timeout).build();
    }

    /** One vector per chunk, in the given order. */
    public List<float[]> embedDocuments(List<KnowledgeChunk> chunks) {
        return embed(chunks.stream().map(GeminiEmbeddingClient::documentText).toList());
    }

    public float[] embedQuery(String question) {
        return embed(List.of(queryText(question))).get(0);
    }

    static String documentText(KnowledgeChunk chunk) {
        return "title: " + chunk.title() + " | text: " + chunk.embeddingText();
    }

    static String queryText(String question) {
        return "task: search result | query: " + question;
    }

    /** One vector per already formatted text, in the given order. */
    List<float[]> embed(List<String> texts) {
        String model = "models/" + ragProperties.getEmbeddingModel();
        Config config = new Config(ragProperties.getEmbeddingDimensions());
        BatchRequest request = new BatchRequest(texts.stream()
                .map(text -> new EmbedRequest(model, new Content(List.of(new Part(text))), config))
                .toList());
        BatchResponse response = call(request);
        return validated(response, texts.size());
    }

    private BatchResponse call(BatchRequest request) {
        String url = geminiConfig.getEndpoint() + "/" + ragProperties.getEmbeddingModel() + ":batchEmbedContents";
        HttpHeaders headers = new HttpHeaders();
        // In a header, not the URL, so the key cannot appear in a logged URL.
        headers.set(API_KEY_HEADER, geminiConfig.getApiKey());
        try {
            return restTemplate.postForObject(url, new HttpEntity<>(request, headers), BatchResponse.class);
        } catch (ResourceAccessException ex) {
            log.error("Gemini embedding request failed before an HTTP response was received (url={})", url, ex);
            throw new LLMException(ApplicationConstants.LLM_TIMEOUT_MESSAGE, ex);
        } catch (HttpStatusCodeException ex) {
            log.error("Gemini embedding request failed with HTTP {} (url={}). Response body: {}",
                    ex.getStatusCode(), url, ex.getResponseBodyAsString());
            throw new LLMException(ApplicationConstants.LLM_REQUEST_FAILED_MESSAGE, ex);
        } catch (RestClientException ex) {
            log.error("Gemini embedding request failed (url={})", url, ex);
            throw new LLMException(ApplicationConstants.LLM_REQUEST_FAILED_MESSAGE, ex);
        }
    }

    /** A missing, short or non-numeric vector would silently corrupt the ranking, so it is an error. */
    private List<float[]> validated(BatchResponse response, int expectedCount) {
        List<Embedding> embeddings = response == null ? null : response.embeddings();
        if (embeddings == null || embeddings.size() != expectedCount) {
            throw invalid("expected " + expectedCount + " embeddings, received "
                    + (embeddings == null ? 0 : embeddings.size()));
        }
        for (Embedding embedding : embeddings) {
            float[] values = embedding == null ? null : embedding.values();
            if (values == null || values.length != ragProperties.getEmbeddingDimensions()) {
                throw invalid("expected " + ragProperties.getEmbeddingDimensions() + " dimensions, received "
                        + (values == null ? 0 : values.length));
            }
            double squares = 0;
            for (float value : values) {
                squares += value * value;
            }
            if (!Double.isFinite(squares) || squares == 0) {
                throw invalid("vector is zero or not finite");
            }
        }
        return embeddings.stream().map(Embedding::values).toList();
    }

    private static LLMException invalid(String reason) {
        log.error("Gemini embedding response is unusable: {}", reason);
        return new LLMException(ApplicationConstants.LLM_REQUEST_FAILED_MESSAGE);
    }

    record BatchRequest(List<EmbedRequest> requests) {
    }

    record EmbedRequest(String model, Content content, Config embedContentConfig) {
    }

    record Content(List<Part> parts) {
    }

    record Part(String text) {
    }

    record Config(int outputDimensionality) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    record BatchResponse(List<Embedding> embeddings) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    record Embedding(float[] values) {
    }
}
