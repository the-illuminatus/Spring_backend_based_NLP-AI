package com.querypilot.rag;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.test.context.support.WithMockUser;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * OPT-IN: compares the two preview modes with the real Gemini API and the real QueryPilot schema, read
 * from the retained database {@code querypilot_s1}. Skipped unless {@code RAG_LIVE=compare}. Needs
 * {@code GEMINI_API_KEY} and {@code QP_PROBE_PG_PASSWORD}; makes four Gemini calls and writes
 * {@code target/rag-live-comparison.json}.
 * <p>
 * The database cannot be changed: Hibernate DDL is off and every session is read-only by default. The
 * SQL is not executed. One run shows the mechanism works; it is not evidence about SQL accuracy.
 */
@SpringBootTest(properties = {"querypilot.rag.enabled=true", "spring.jpa.hibernate.ddl-auto=none"})
@AutoConfigureMockMvc
@ActiveProfiles("test")
@WithMockUser(username = "rag-live-comparison@example.com")
@EnabledIfEnvironmentVariable(named = "RAG_LIVE", matches = "compare")
class GeminiLiveComparisonTest {

    @DynamicPropertySource
    static void liveSettings(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", () -> "jdbc:postgresql://localhost:5432/querypilot_s1"
                + "?options=-c%20default_transaction_read_only=on");
        registry.add("spring.datasource.driver-class-name", () -> "org.postgresql.Driver");
        registry.add("spring.datasource.username", () -> System.getenv().getOrDefault("SPRING_DATASOURCE_USERNAME", "postgres"));
        registry.add("spring.datasource.password", () -> System.getenv("QP_PROBE_PG_PASSWORD"));
        registry.add("gemini.api-key", () -> System.getenv("GEMINI_API_KEY"));
        registry.add("gemini.model", () -> System.getenv().getOrDefault("GEMINI_MODEL", "gemini-flash-latest"));
        registry.add("gemini.timeout", () -> "60000");
    }

    @Autowired private MockMvc mockMvc;
    @Autowired private JdbcTemplate jdbcTemplate;

    @Test
    void compareTraditionalAndRag() throws Exception {
        assertThat(jdbcTemplate.queryForObject("SELECT current_database()", String.class)).isEqualTo("querypilot_s1");
        assertThat(jdbcTemplate.queryForObject("SHOW transaction_read_only", String.class)).isEqualTo("on");
        long historyBefore = historyCount();

        ArrayNode results = new ObjectMapper().createArrayNode();
        for (boolean useKnowledge : new boolean[]{false, true}) {
            long start = System.nanoTime();
            MockHttpServletResponse response = mockMvc.perform(post("/api/v1/rag/preview")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content("{\"question\":\"" + RetrievalQuestions.FAILED_QUERIES + "\",\"useKnowledge\":" + useKnowledge + "}"))
                    .andReturn().getResponse();
            ObjectNode result = results.addObject();
            result.put("httpStatus", response.getStatus());
            result.put("latencyMs", (System.nanoTime() - start) / 1_000_000);
            result.set("response", new ObjectMapper().readTree(response.getContentAsString(StandardCharsets.UTF_8)));
        }
        Files.writeString(Path.of("target/rag-live-comparison.json"),
                new ObjectMapper().writerWithDefaultPrettyPrinter().writeValueAsString(results));

        assertThat(results).allSatisfy(result -> assertThat(result.get("httpStatus").asInt()).isEqualTo(200));
        assertThat(results.get(1).at("/response/data/sources").findValuesAsText("id")).contains("rule-failed-queries");
        assertThat(results.get(1).at("/response/data/prompt").asText()).contains("Failed queries are recorded only in query_job");
        assertThat(historyCount()).isEqualTo(historyBefore);
    }

    private long historyCount() {
        return jdbcTemplate.queryForObject("SELECT COUNT(*) FROM query_history", Long.class);
    }
}
