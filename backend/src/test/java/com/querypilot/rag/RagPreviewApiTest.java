package com.querypilot.rag;

import com.querypilot.client.DatabaseClient;
import com.querypilot.client.LLMClient;
import com.querypilot.constant.ApplicationConstants;
import com.querypilot.dto.request.LLMRequest;
import com.querypilot.dto.response.LLMResponse;
import com.querypilot.exception.LLMException;
import com.querypilot.prompt.MetadataFixtures;
import com.querypilot.prompt.PromptBuilder;
import com.querypilot.repository.QueryHistoryRepository;
import com.querypilot.service.MetadataService;
import com.querypilot.service.QueryExecutionService;
import com.querypilot.service.QueryHistoryService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.http.MediaType;
import org.springframework.security.test.context.support.WithAnonymousUser;
import org.springframework.security.test.context.support.WithMockUser;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.closeTo;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.hasSize;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** The preview endpoint end to end, with recorded embeddings and a stubbed model. */
@SpringBootTest(properties = "querypilot.rag.enabled=true")
@AutoConfigureMockMvc
@ActiveProfiles("test")
@WithMockUser(username = "preview@example.com")
class RagPreviewApiTest {

    private static final String SQL = "SELECT COUNT(*) FROM query_job WHERE status = 'FAILED'";

    @TestConfiguration
    static class FixedSchema {
        @Bean
        @Primary
        MetadataService fixedMetadataService() {
            return MetadataFixtures.metadataService();
        }
    }

    @Autowired private MockMvc mockMvc;
    @Autowired private QueryHistoryRepository historyRepository;
    @MockitoBean private LLMClient llmClient;
    @MockitoBean private GeminiEmbeddingClient embeddingClient;
    @MockitoSpyBean private QueryExecutionService queryExecutionService;
    @MockitoSpyBean private DatabaseClient databaseClient;
    @MockitoSpyBean private QueryHistoryService queryHistoryService;

    private long historyBefore;

    @BeforeEach
    void setUp() {
        historyBefore = historyRepository.count();
        RecordedEmbeddings recorded = new RecordedEmbeddings();
        when(embeddingClient.embedDocuments(anyList())).thenAnswer(call -> recorded.embedDocuments(call.getArgument(0)));
        when(embeddingClient.embedQuery(any())).thenAnswer(call -> recorded.embedQuery(call.getArgument(0)));
        modelReturns(SQL);
    }

    /** Whatever a test did, nothing was executed and no history was written. */
    @AfterEach
    void nothingExecutedOrSaved() {
        verifyNoInteractions(queryExecutionService, databaseClient, queryHistoryService);
        assertThat(historyRepository.count()).isEqualTo(historyBefore);
    }

    private void modelReturns(String sql) {
        when(llmClient.generate(any())).thenReturn(LLMResponse.builder().content(sql).model("model-x")
                .promptTokens(100).outputTokens(12).totalTokens(150).build());
    }

    private ResultActions preview(String body) throws Exception {
        return mockMvc.perform(post("/api/v1/rag/preview").contentType(MediaType.APPLICATION_JSON).content(body));
    }

    private String promptSentToModel() {
        ArgumentCaptor<LLMRequest> sent = ArgumentCaptor.forClass(LLMRequest.class);
        verify(llmClient).generate(sent.capture());
        return sent.getValue().getPrompt();
    }

    @Test
    void ragPreviewShowsSourcesPromptSqlAndUsage() throws Exception {
        preview("{\"question\":\"How many queries failed?\"}")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.message").value(ApplicationConstants.RAG_PREVIEW_SUCCESS_MESSAGE))
                .andExpect(jsonPath("$.data.question").value("How many queries failed?"))
                .andExpect(jsonPath("$.data.knowledgeUsed").value(true))
                .andExpect(jsonPath("$.data.sources", hasSize(3)))
                .andExpect(jsonPath("$.data.sources[0].id").value("rule-failed-queries"))
                .andExpect(jsonPath("$.data.sources[0].type").value("RULE"))
                .andExpect(jsonPath("$.data.sources[0].title").value("Where failed queries are recorded"))
                .andExpect(jsonPath("$.data.sources[0].score", closeTo(0.77, 0.01)))
                .andExpect(jsonPath("$.data.prompt", containsString("Failed queries are recorded only in query_job")))
                .andExpect(jsonPath("$.data.promptTruncated").value(false))
                .andExpect(jsonPath("$.data.sql").value(SQL))
                .andExpect(jsonPath("$.data.validation.passed").value(true))
                .andExpect(jsonPath("$.data.validation.message").isEmpty())
                .andExpect(jsonPath("$.data.validation.note", containsString("does not mean the SQL is correct or safe")))
                .andExpect(jsonPath("$.data.tokens.prompt").value(100))
                .andExpect(jsonPath("$.data.tokens.output").value(12))
                .andExpect(jsonPath("$.data.tokens.total").value(150))
                .andExpect(jsonPath("$.data.models.generation").value("model-x"))
                .andExpect(jsonPath("$.data.models.embedding").value("gemini-embedding-2"))
                .andExpect(jsonPath("$.data.executed").value(false));

        assertThat(promptSentToModel()).contains("BUSINESS KNOWLEDGE", "TABLE: saved_queries");
    }

    @Test
    void withoutKnowledgeTheExactTraditionalPromptIsSentAndNothingIsEmbedded() throws Exception {
        preview("{\"question\":\"How many queries failed?\",\"useKnowledge\":false}")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.knowledgeUsed").value(false))
                .andExpect(jsonPath("$.data.sources", hasSize(0)))
                .andExpect(jsonPath("$.data.models.embedding").isEmpty())
                .andExpect(jsonPath("$.data.executed").value(false));

        String traditional = new PromptBuilder()
                .buildPrompt("How many queries failed?", MetadataFixtures.metadata());
        assertThat(promptSentToModel()).isEqualTo(traditional);
        verifyNoInteractions(embeddingClient);
    }

    @Test
    void rejectedSqlIsShownWithTheReason() throws Exception {
        modelReturns("DELETE FROM users");

        preview("{\"question\":\"How many queries failed?\"}")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.sql").value("DELETE FROM users"))
                .andExpect(jsonPath("$.data.validation.passed").value(false))
                .andExpect(jsonPath("$.data.validation.message")
                        .value(ApplicationConstants.SQL_ONLY_SELECT_ALLOWED_MESSAGE))
                .andExpect(jsonPath("$.data.executed").value(false));
    }

    @Test
    void embeddingFailureIs502AndNeverFallsBackToTheTraditionalPrompt() throws Exception {
        doThrow(new LLMException(ApplicationConstants.LLM_REQUEST_FAILED_MESSAGE))
                .when(embeddingClient).embedQuery(any());

        preview("{\"question\":\"How many queries failed?\"}")
                .andExpect(status().isBadGateway())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.message").value(ApplicationConstants.LLM_REQUEST_FAILED_MESSAGE));

        verify(llmClient, never()).generate(any());
    }

    @Test
    void blankAndTooLongQuestionsAreRejectedBeforeAnyModelCall() throws Exception {
        preview("{\"question\":\" \"}").andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.data.question").value("Question is required."));
        preview("{\"question\":\"" + "x".repeat(RagPreviewRequest.MAX_QUESTION_LENGTH + 1) + "\"}")
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.data.question", containsString("at most 1000 characters")));

        verifyNoInteractions(llmClient, embeddingClient);
    }

    @Test
    @WithAnonymousUser
    void requiresAuthentication() throws Exception {
        preview("{\"question\":\"How many queries failed?\"}").andExpect(status().isUnauthorized());

        verifyNoInteractions(llmClient, embeddingClient);
    }
}
