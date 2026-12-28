package com.querypilot.rag;

import com.querypilot.client.GeminiClient;
import com.querypilot.config.GeminiConfig;
import com.querypilot.config.RagProperties;
import com.querypilot.constant.ApplicationConstants;
import com.querypilot.dto.request.LLMRequest;
import com.querypilot.dto.response.LLMResponse;
import com.querypilot.exception.LLMException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.restclient.RestTemplateBuilder;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.test.web.client.ResponseCreator;

import java.net.SocketTimeoutException;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.content;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withException;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

/** Wire format and error handling of the two Gemini calls, against a stubbed HTTP layer. */
@ExtendWith(OutputCaptureExtension.class)
class GeminiHttpClientsTest {

    private static final String SECRET = "secret-key-value";

    private final GeminiConfig gemini = new GeminiConfig();
    private final RagProperties rag = new RagProperties();
    private MockRestServiceServer server;

    @BeforeEach
    void setUp() {
        gemini.setApiKey(SECRET);
        gemini.setEndpoint("https://gemini.test/models");
        gemini.setModel("some-alias");
        gemini.setTimeout(1000);
        rag.setEmbeddingDimensions(2);
    }

    private RestTemplateBuilder stubbed() {
        return new RestTemplateBuilder().additionalCustomizers(
                template -> server = MockRestServiceServer.bindTo(template).build());
    }

    private GeminiEmbeddingClient embeddingClient(ResponseCreator response) {
        GeminiEmbeddingClient client = new GeminiEmbeddingClient(gemini, rag, stubbed());
        server.expect(requestTo("https://gemini.test/models/gemini-embedding-2:batchEmbedContents"))
                .andRespond(response);
        return client;
    }

    private static ResponseCreator json(String body) {
        return withSuccess(body, MediaType.APPLICATION_JSON);
    }

    @Test
    void sendsOneRequestEntryPerTextWithTheKeyInAHeader() {
        GeminiEmbeddingClient client = new GeminiEmbeddingClient(gemini, rag, stubbed());
        server.expect(requestTo("https://gemini.test/models/gemini-embedding-2:batchEmbedContents"))
                .andExpect(header("x-goog-api-key", SECRET))
                .andExpect(content().string(org.hamcrest.Matchers.not(org.hamcrest.Matchers.containsString("askType"))))
                .andExpect(content().json("""
                        {"requests": [
                          {"model": "models/gemini-embedding-2", "content": {"parts": [{"text": "a"}]},
                           "embedContentConfig": {"outputDimensionality": 2}},
                          {"model": "models/gemini-embedding-2", "content": {"parts": [{"text": "b"}]},
                           "embedContentConfig": {"outputDimensionality": 2}}]}"""))
                .andRespond(json("{\"embeddings\":[{\"values\":[1,0]},{\"values\":[0,0.5]}],\"usageMetadata\":{}}"));

        assertThat(client.embed(List.of("a", "b"))).containsExactly(new float[]{1, 0}, new float[]{0, 0.5f});
        server.verify();
    }

    @Test
    void questionUsesTheDocumentedSearchQueryFormat() {
        assertThat(GeminiEmbeddingClient.queryText("x?")).isEqualTo("task: search result | query: x?");
    }

    @ParameterizedTest
    @ValueSource(strings = {"{}", "{\"embeddings\":[]}", "{\"embeddings\":[{\"values\":[1]}]}", "{\"embeddings\":[{}]}",
            "{\"embeddings\":[{\"values\":[0,0]}]}", "{\"embeddings\":[{\"values\":[1,0]},{\"values\":[1,0]}]}"})
    void unusableEmbeddingResponseIsAnError(String body) {
        assertThatThrownBy(() -> embeddingClient(json(body)).embedQuery("q"))
                .isInstanceOf(LLMException.class).hasMessage(ApplicationConstants.LLM_REQUEST_FAILED_MESSAGE);
    }

    @Test
    void httpErrorAndTimeoutBecomeTheExistingMessagesWithoutLoggingTheKey(CapturedOutput output) {
        assertThatThrownBy(() -> embeddingClient(withStatus(HttpStatus.TOO_MANY_REQUESTS)).embedQuery("q"))
                .isInstanceOf(LLMException.class).hasMessage(ApplicationConstants.LLM_REQUEST_FAILED_MESSAGE);
        assertThatThrownBy(() -> embeddingClient(withException(new SocketTimeoutException())).embedQuery("q"))
                .isInstanceOf(LLMException.class).hasMessage(ApplicationConstants.LLM_TIMEOUT_MESSAGE);

        assertThat(output).contains("Gemini embedding request failed").doesNotContain(SECRET);
    }

    @Test
    void generationReportsModelVersionAndTokensAndSendsTheSameRequestAsBefore() {
        GeminiClient client = new GeminiClient(gemini, stubbed());
        server.expect(requestTo("https://gemini.test/models/some-alias:generateContent?key=" + SECRET))
                .andExpect(content().string("{\"contents\":[{\"parts\":[{\"text\":\"p\"}]}]}"))
                .andRespond(json("""
                        {"candidates":[{"content":{"parts":[{"text":"SELECT 1"}]}}], "modelVersion":"some-model-3",
                         "usageMetadata":{"promptTokenCount":10,"candidatesTokenCount":4,"totalTokenCount":20}}"""));

        assertThat(client.generate(LLMRequest.builder().prompt("p").build())).isEqualTo(LLMResponse.builder()
                .content("SELECT 1").model("some-model-3").promptTokens(10).outputTokens(4).totalTokens(20).build());
    }

    @Test
    void generationWithoutUsageDataStillWorks() {
        GeminiClient client = new GeminiClient(gemini, stubbed());
        server.expect(requestTo("https://gemini.test/models/some-alias:generateContent?key=" + SECRET))
                .andRespond(json("{\"candidates\":[{\"content\":{\"parts\":[{\"text\":\"SELECT 1\"}]}}]}"));

        assertThat(client.generate(LLMRequest.builder().prompt("p").build()))
                .isEqualTo(LLMResponse.builder().content("SELECT 1").model("some-alias").build());
    }
}
