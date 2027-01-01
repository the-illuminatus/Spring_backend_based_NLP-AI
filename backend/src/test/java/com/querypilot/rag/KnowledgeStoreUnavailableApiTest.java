package com.querypilot.rag;

import com.querypilot.client.LLMClient;
import com.querypilot.config.RagProperties;
import com.querypilot.constant.ApplicationConstants;
import com.querypilot.dto.response.LLMResponse;
import com.querypilot.prompt.MetadataFixtures;
import com.querypilot.service.MetadataService;
import com.zaxxer.hikari.HikariDataSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.http.MediaType;
import org.springframework.security.test.context.support.WithMockUser;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.DriverManager;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** The whole application with {@code store=postgres} and a knowledge database that nobody listens for. */
@SpringBootTest(properties = {
        "querypilot.rag.enabled=true",
        "querypilot.rag.store=postgres",
        "querypilot.rag.postgres.url=jdbc:postgresql://127.0.0.1:1/querypilot_rag",
        "querypilot.rag.postgres.username=qp_rag_app",
        "querypilot.rag.postgres.password=not-a-real-password"})
@AutoConfigureMockMvc
@ActiveProfiles("test")
@WithMockUser(username = "preview@example.com")
@ExtendWith(OutputCaptureExtension.class)
class KnowledgeStoreUnavailableApiTest {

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

    private ResultActions preview(boolean useKnowledge) throws Exception {
        return mockMvc.perform(post("/api/v1/rag/preview").contentType(MediaType.APPLICATION_JSON)
                .content("{\"question\":\"How many queries failed?\",\"useKnowledge\":" + useKnowledge + "}"));
    }

    @Test
    void previewWithKnowledgeIs503WithoutAnyModelCallOrFallback(CapturedOutput output) throws Exception {
        preview(true).andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.message").value(ApplicationConstants.KNOWLEDGE_STORE_UNAVAILABLE_MESSAGE))
                .andExpect(jsonPath("$.data").doesNotExist());

        verifyNoInteractions(embeddingClient, llmClient);
        assertThat(context.getBeansOfType(KnowledgeIndex.class).values())
                .singleElement().isInstanceOf(PgKnowledgeIndex.class);
        assertThat(output).contains("the database cannot be reached (SQLState 08001)")
                .doesNotContain("not-a-real-password", "127.0.0.1:1");
    }

    @Test
    void previewWithoutKnowledgeStillWorks() throws Exception {
        when(llmClient.generate(any())).thenReturn(LLMResponse.builder().content("SELECT 1").build());

        preview(false).andExpect(status().isOk()).andExpect(jsonPath("$.data.sql").value("SELECT 1"));
        verifyNoInteractions(embeddingClient);
    }

    @Test
    void operationalDataSourceIsTheOnlyOneAndKeepsItsSettings() throws Exception {
        DataSource operational = context.getBean(DataSource.class); // fails if there are two
        try (Connection connection = operational.getConnection()) {
            assertThat(connection.getMetaData().getURL()).startsWith("jdbc:h2:mem:querypilot_test");
        }
        assertThat(operational).isInstanceOf(HikariDataSource.class);
        assertThat(((HikariDataSource) operational).getPoolName()).isNotEqualTo("rag-knowledge");
    }

    /** DriverManager's login timeout is global: a pool that changes it also changes the operational one. */
    @Test
    void knowledgePoolDoesNotChangeTheGlobalLoginTimeout() throws Exception {
        int before = DriverManager.getLoginTimeout();
        try {
            DriverManager.setLoginTimeout(27);
            RagProperties properties = context.getBean(RagProperties.class);
            try (HikariDataSource pool = PgConnectionPool.open(properties.getPostgres(), null, null)) {
                assertThat(pool.isRunning()).isTrue();
                assertThat(DriverManager.getLoginTimeout()).isEqualTo(27);
            }
        } finally {
            DriverManager.setLoginTimeout(before);
        }
    }
}
