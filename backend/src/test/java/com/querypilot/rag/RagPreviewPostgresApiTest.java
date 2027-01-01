package com.querypilot.rag;

import com.querypilot.client.LLMClient;
import com.querypilot.constant.ApplicationConstants;
import com.querypilot.dto.response.LLMResponse;
import com.querypilot.prompt.MetadataFixtures;
import com.querypilot.service.MetadataService;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.http.MediaType;
import org.springframework.security.test.context.support.WithMockUser;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.hasSize;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * The whole application with a real pgvector database that is started, lost and found again. Each
 * method starts a new application; the second one uses the vectors that the first one stored.
 */
@SpringBootTest(properties = {"querypilot.rag.enabled=true", "querypilot.rag.store=postgres"})
@AutoConfigureMockMvc
@ActiveProfiles("test")
@WithMockUser(username = "preview@example.com")
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_EACH_TEST_METHOD)
@EnabledIfEnvironmentVariable(named = PgVectorTestDatabase.URL, matches = ".+")
class RagPreviewPostgresApiTest {

    private static PgVectorTestDatabase.Proxy proxy;
    private static String model;

    @DynamicPropertySource
    static void knowledgeDatabase(DynamicPropertyRegistry registry) {
        if (proxy == null) {
            proxy = new PgVectorTestDatabase.Proxy();
            model = PgVectorTestDatabase.newModel();
        }
        registry.add("querypilot.rag.embedding-model", () -> model);
        registry.add("querypilot.rag.postgres.url", proxy::url);
        registry.add("querypilot.rag.postgres.username", () -> "qp_rag_app");
        registry.add("querypilot.rag.postgres.password", PgVectorTestDatabase::appPassword);
    }

    @TestConfiguration
    static class FixedSchema {
        @Bean
        @Primary
        MetadataService fixedMetadataService() {
            return MetadataFixtures.metadataService();
        }
    }

    @Autowired private MockMvc mockMvc;
    @Autowired private ApplicationContext context;
    @MockitoBean private LLMClient llmClient;
    @MockitoBean private GeminiEmbeddingClient embeddingClient;

    @BeforeEach
    void setUp() {
        RecordedEmbeddings recorded = new RecordedEmbeddings();
        when(embeddingClient.embedDocuments(anyList())).thenAnswer(call -> recorded.embedDocuments(call.getArgument(0)));
        when(embeddingClient.embedQuery(any())).thenAnswer(call -> recorded.embedQuery(call.getArgument(0)));
        when(llmClient.generate(any())).thenReturn(LLMResponse.builder().content("SELECT 1").build());
    }

    @AfterAll
    static void cleanUp() throws Exception {
        if (proxy != null) {
            proxy.close();
            PgVectorTestDatabase.deleteRowsOfThisRun();
        }
    }

    private ResultActions preview(boolean useKnowledge) throws Exception {
        return mockMvc.perform(post("/api/v1/rag/preview").contentType(MediaType.APPLICATION_JSON)
                .content("{\"question\":\"How many queries failed?\",\"useKnowledge\":" + useKnowledge + "}"));
    }

    private void previewFindsTheUsualKnowledge() throws Exception {
        preview(true).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.sources", hasSize(3)))
                .andExpect(jsonPath("$.data.sources[0].id").value("rule-failed-queries"));
    }

    @Test
    @Order(1)
    void aDatabaseLostWhileRunningGives503AndNoFallbackUntilItIsBack() throws Exception {
        previewFindsTheUsualKnowledge();
        clearInvocations(embeddingClient, llmClient);

        proxy.cut();
        try {
            preview(true).andExpect(status().isServiceUnavailable())
                    .andExpect(jsonPath("$.success").value(false))
                    .andExpect(jsonPath("$.message").value(ApplicationConstants.KNOWLEDGE_STORE_UNAVAILABLE_MESSAGE));
            verifyNoInteractions(embeddingClient, llmClient);
            assertThat(context.getBeansOfType(KnowledgeIndex.class).values())
                    .singleElement().isInstanceOf(PgKnowledgeIndex.class);

            preview(false).andExpect(status().isOk());
            verifyNoInteractions(embeddingClient);
        } finally {
            proxy.restore();
        }

        previewFindsTheUsualKnowledge();
        verify(embeddingClient, never()).embedDocuments(anyList());
    }

    @Test
    @Order(2)
    void aRestartedApplicationUsesTheStoredVectors() throws Exception {
        assertThat(PgVectorTestDatabase.rows(model)).as("stored by the previous application").isEqualTo(15);

        previewFindsTheUsualKnowledge();

        verify(embeddingClient, never()).embedDocuments(anyList());
        assertThat(PgVectorTestDatabase.rows(model)).isEqualTo(15);
    }
}
