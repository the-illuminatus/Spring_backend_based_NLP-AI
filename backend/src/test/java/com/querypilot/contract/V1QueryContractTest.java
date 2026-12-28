package com.querypilot.contract;

import com.fasterxml.jackson.databind.JsonNode;
import com.querypilot.client.LLMClient;
import com.querypilot.dto.response.LLMResponse;
import com.querypilot.dto.response.PromptResponse;
import com.querypilot.dto.response.QueryExecutionResponse;
import com.querypilot.exception.LLMException;
import com.querypilot.repository.QueryHistoryRepository;
import com.querypilot.service.PromptService;
import com.querypilot.service.QueryExecutionService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.test.context.support.WithMockUser;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.RequestBuilder;

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static com.querypilot.contract.ContractJson.assertJsonContentType;
import static com.querypilot.contract.ContractJson.assertMatchesGolden;
import static com.querypilot.contract.ContractJson.assertNoLocation;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * T-1: Boot 3.2.4 contract baseline for {@code POST /api/v1/query/generate}.
 *
 * <p>The real controller, {@code QueryServiceImpl}, SQL validator, exception
 * handler, security chain and history service run. Mocked: {@link LLMClient}
 * (no model call is ever made) and {@link PromptService} (no metadata
 * introspection). {@link QueryExecutionService} is a spy: it executes against
 * the in-memory H2 test database unless a test stubs a fixed result.
 *
 * <p>H2 results characterise H2's JDBC types only; they do not prove PostgreSQL
 * behaviour (owner decision 5).
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class V1QueryContractTest {

    private static final String ENDPOINT = "/api/v1/query/generate";

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private QueryHistoryRepository queryHistoryRepository;

    @MockitoBean
    private LLMClient llmClient;

    @MockitoBean
    private PromptService promptService;

    @MockitoSpyBean
    private QueryExecutionService queryExecutionService;

    private LocalDateTime windowStart;
    private LocalDateTime windowEnd;

    @BeforeEach
    void stubPrompt() {
        when(promptService.buildPrompt(any())).thenReturn(PromptResponse.builder().prompt("fixture prompt").build());
    }

    @AfterEach
    void cleanUp() {
        queryHistoryRepository.deleteAll();
    }

    private MockHttpServletResponse perform(RequestBuilder request) throws Exception {
        windowStart = LocalDateTime.now();
        MockHttpServletResponse response = mockMvc.perform(request).andReturn().getResponse();
        windowEnd = LocalDateTime.now();
        return response;
    }

    private static RequestBuilder generate(String jsonBody) {
        return post(ENDPOINT).contentType(MediaType.APPLICATION_JSON).content(jsonBody);
    }

    private void modelReturns(String sql) {
        when(llmClient.generate(any())).thenReturn(LLMResponse.builder().content(sql).build());
    }

    private void executionReturns(String sql, QueryExecutionResponse result) {
        doReturn(result).when(queryExecutionService).execute(sql);
    }

    private static Map<String, Object> row(Object... keyValues) {
        Map<String, Object> row = new LinkedHashMap<>();
        for (int i = 0; i < keyValues.length; i += 2) {
            row.put((String) keyValues[i], keyValues[i + 1]);
        }
        return row;
    }

    // ---------------------------------------------------------------- success

    @Test
    @WithMockUser(username = "alice@querypilot.test")
    void generate_success_matches_v1_contract() throws Exception {
        String sql = "SELECT id, name FROM customers ORDER BY id";
        modelReturns(sql);
        executionReturns(sql, QueryExecutionResponse.builder().sql(sql).executionTimeMs(12).rowCount(2)
                .columns(List.of("id", "name"))
                .rows(List.of(row("id", 1, "name", "Alice"), row("id", 2, "name", "Bob")))
                .build());

        MockHttpServletResponse response = perform(generate("{\"question\":\"show me all customers\"}"));

        assertThat(response.getStatus()).isEqualTo(200);
        assertJsonContentType(response);
        assertNoLocation(response);
        assertMatchesGolden("v1-generate-success.json", response.getContentAsString(), windowStart, windowEnd);
        // The success path records one history entry for the caller.
        assertThat(queryHistoryRepository.findAll()).singleElement()
                .satisfies(h -> assertThat(h.getUserEmail()).isEqualTo("alice@querypilot.test"));
    }

    @Test
    @WithMockUser(username = "alice@querypilot.test")
    void generate_success_includes_null_columns_and_rows() throws Exception {
        // QueryExecutionResponse has no @JsonInclude: null fields are written as null, not omitted.
        modelReturns("SELECT nothing");
        executionReturns("SELECT nothing", QueryExecutionResponse.builder().sql("SELECT nothing")
                .executionTimeMs(0).rowCount(0).columns(null).rows(null).build());

        MockHttpServletResponse response = perform(generate("{\"question\":\"nothing\"}"));

        assertThat(response.getStatus()).isEqualTo(200);
        assertJsonContentType(response);
        assertMatchesGolden("v1-generate-null-collections.json", response.getContentAsString(), windowStart, windowEnd);
    }

    @Test
    @WithMockUser(username = "alice@querypilot.test")
    void generate_success_includes_null_row_values() throws Exception {
        modelReturns("SELECT nullable");
        List<Map<String, Object>> rows = new ArrayList<>();
        rows.add(row("present", "x", "missing", null));
        executionReturns("SELECT nullable", QueryExecutionResponse.builder().sql("SELECT nullable")
                .executionTimeMs(1).rowCount(1).columns(List.of("present", "missing")).rows(rows).build());

        MockHttpServletResponse response = perform(generate("{\"question\":\"nullable\"}"));

        assertThat(response.getStatus()).isEqualTo(200);
        assertMatchesGolden("v1-generate-null-row-value.json", response.getContentAsString(), windowStart, windowEnd);
    }

    @Test
    @WithMockUser(username = "alice@querypilot.test")
    void generate_success_serialises_typed_row_values() throws Exception {
        // Deterministic fixture (no JVM-zone dependence): java.sql.Timestamp is built from an Instant.
        List<Map<String, Object>> rows = new ArrayList<>();
        rows.add(row(
                "int_value", 1,
                "long_value", 9007199254740993L,
                "decimal_value", new BigDecimal("12.50"),
                "double_value", 1.5d,
                "boolean_value", true,
                "string_value", "Alice",
                "uuid_value", UUID.fromString("00000000-0000-0000-0000-000000000001"),
                "sql_timestamp_value", Timestamp.from(Instant.parse("2026-01-02T03:04:05.123456789Z")),
                "local_date_time_value", LocalDateTime.of(2026, 1, 2, 3, 4, 5, 123_456_700),
                "null_value", null));
        modelReturns("SELECT typed");
        executionReturns("SELECT typed", QueryExecutionResponse.builder().sql("SELECT typed")
                .executionTimeMs(3).rowCount(1).columns(new ArrayList<>(rows.get(0).keySet())).rows(rows).build());

        MockHttpServletResponse response = perform(generate("{\"question\":\"typed\"}"));

        assertThat(response.getStatus()).isEqualTo(200);
        // Captured on Boot 3.2.4: java.sql.Timestamp is written in UTC, truncated to milliseconds,
        // with a +00:00 offset; LocalDateTime keeps full precision with no offset.
        assertMatchesGolden("v1-generate-typed-rows-stubbed.json", response.getContentAsString(), windowStart, windowEnd);
    }

    @Test
    @WithMockUser(username = "alice@querypilot.test")
    void generate_success_serialises_h2_jdbc_values() throws Exception {
        String sql = "SELECT CAST(1 AS INTEGER) AS int_col, CAST(9007199254740993 AS BIGINT) AS bigint_col, "
                + "CAST(12.50 AS DECIMAL(10,2)) AS decimal_col, CAST(1.5 AS DOUBLE PRECISION) AS double_col, "
                + "TRUE AS bool_col, 'Alice' AS text_col, DATE '2026-01-02' AS date_col, "
                + "TIMESTAMP '2026-01-02 03:04:05.123456' AS ts_col, CAST(NULL AS VARCHAR) AS null_col";
        modelReturns(sql);

        MockHttpServletResponse response = perform(generate("{\"question\":\"h2 typed\"}"));

        assertThat(response.getStatus()).isEqualTo(200);
        // Rule captured on Boot 3.2.4 with JVM zone Asia/Calcutta: H2 returns the TIMESTAMP as
        // java.sql.Timestamp in the JVM default zone; Jackson writes it in UTC with millisecond
        // precision. The expected value is derived from that rule so the test is zone-independent.
        String tsColUtc = LocalDateTime.of(2026, 1, 2, 3, 4, 5, 123_456_000)
                .atZone(ZoneId.systemDefault()).withZoneSameInstant(ZoneOffset.UTC)
                .format(DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS'+00:00'"));
        assertMatchesGolden("v1-generate-h2-typed-literals.json", Map.of("sql", sql, "tsColUtc", tsColUtc),
                response.getContentAsString(), windowStart, windowEnd);
    }

    // ------------------------------------------------------------- validation

    @Test
    @WithMockUser(username = "alice@querypilot.test")
    void generate_blank_question_returns_validation_envelope() throws Exception {
        MockHttpServletResponse response = perform(generate("{\"question\":\"   \"}"));

        assertThat(response.getStatus()).isEqualTo(400);
        assertJsonContentType(response);
        assertMatchesGolden("validation-question-required-400.json", response.getContentAsString(), windowStart, windowEnd);
        verify(llmClient, never()).generate(any());
    }

    @Test
    @WithMockUser(username = "alice@querypilot.test")
    void generate_missing_or_null_question_returns_validation_envelope() throws Exception {
        for (String body : List.of("{}", "{\"question\":null}")) {
            MockHttpServletResponse response = perform(generate(body));

            assertThat(response.getStatus()).as(body).isEqualTo(400);
            assertMatchesGolden("validation-question-required-400.json", response.getContentAsString(), windowStart, windowEnd);
        }
        verify(llmClient, never()).generate(any());
    }

    @Test
    @WithMockUser(username = "alice@querypilot.test")
    void generate_malformed_json_returns_generic_500() throws Exception {
        // Captured on Boot 3.2.4: HttpMessageNotReadableException falls through to the
        // catch-all handler. Baseline only; not a statement that this is desirable.
        MockHttpServletResponse response = perform(generate("{\"question\":"));

        assertThat(response.getStatus()).isEqualTo(500);
        assertJsonContentType(response);
        assertMatchesGolden("generic-error-500.json", response.getContentAsString(), windowStart, windowEnd);
        verify(llmClient, never()).generate(any());
    }

    @Test
    @WithMockUser(username = "alice@querypilot.test")
    void generate_empty_body_returns_generic_500() throws Exception {
        MockHttpServletResponse response = perform(generate(""));

        assertThat(response.getStatus()).isEqualTo(500);
        assertMatchesGolden("generic-error-500.json", response.getContentAsString(), windowStart, windowEnd);
    }

    // ---------------------------------------------------------- pipeline errors

    @Test
    @WithMockUser(username = "alice@querypilot.test")
    void generate_model_timeout_returns_502() throws Exception {
        when(llmClient.generate(any()))
                .thenThrow(new LLMException("The AI model did not respond in time. Please try again."));

        MockHttpServletResponse response = perform(generate("{\"question\":\"slow\"}"));

        assertThat(response.getStatus()).isEqualTo(502);
        assertJsonContentType(response);
        assertMatchesGolden("v1-llm-timeout-502.json", response.getContentAsString(), windowStart, windowEnd);
    }

    @Test
    @WithMockUser(username = "alice@querypilot.test")
    void generate_rejected_sql_returns_400_from_the_real_validator() throws Exception {
        modelReturns("DELETE FROM customers");

        MockHttpServletResponse response = perform(generate("{\"question\":\"delete everything\"}"));

        assertThat(response.getStatus()).isEqualTo(400);
        assertJsonContentType(response);
        assertMatchesGolden("v1-invalid-sql-400.json", response.getContentAsString(), windowStart, windowEnd);
        verify(queryExecutionService, never()).execute(any());
    }

    @Test
    @WithMockUser(username = "alice@querypilot.test")
    void generate_execution_failure_returns_500_without_database_details() throws Exception {
        modelReturns("SELECT * FROM table_that_does_not_exist");

        MockHttpServletResponse response = perform(generate("{\"question\":\"missing table\"}"));

        assertThat(response.getStatus()).isEqualTo(500);
        assertJsonContentType(response);
        assertMatchesGolden("v1-execution-failure-500.json", response.getContentAsString(), windowStart, windowEnd);
        assertThat(response.getContentAsString()).doesNotContainIgnoringCase("table_that_does_not_exist");
    }

    // -------------------------------------------------------- authentication

    @Test
    void generate_without_authentication_returns_401_envelope() throws Exception {
        MockHttpServletResponse response = perform(generate("{\"question\":\"x\"}"));

        assertThat(response.getStatus()).isEqualTo(401);
        assertJsonContentType(response);
        assertMatchesGolden("unauthorized-401.json", response.getContentAsString(), windowStart, windowEnd);
        verify(llmClient, never()).generate(any());
    }

    // ------------------------------------------------- security headers (separate)

    @Test
    @WithMockUser(username = "alice@querypilot.test")
    void security_headers_baseline_for_v1_responses() throws Exception {
        modelReturns("SELECT 1");
        executionReturns("SELECT 1", QueryExecutionResponse.builder().sql("SELECT 1").executionTimeMs(0)
                .rowCount(0).columns(List.of()).rows(List.of()).build());
        JsonNode expected = ContractJson.golden("security-headers.json", Map.of());

        assertThat(ContractJson.securityHeaders(perform(generate("{\"question\":\"one\"}")))).as("200").isEqualTo(expected);
        assertThat(ContractJson.securityHeaders(perform(generate("{\"question\":\"\"}")))).as("400").isEqualTo(expected);
        assertThat(ContractJson.securityHeaders(perform(generate("{\"question\":")))).as("500").isEqualTo(expected);
    }

    @Test
    void security_headers_baseline_for_401() throws Exception {
        assertThat(ContractJson.securityHeaders(perform(generate("{\"question\":\"x\"}"))))
                .isEqualTo(ContractJson.golden("security-headers.json", Map.of()));
    }
}
