package com.querypilot.contract;

import com.fasterxml.jackson.databind.JsonNode;
import com.querypilot.client.LLMClient;
import com.querypilot.dto.response.LLMResponse;
import com.querypilot.dto.response.PromptResponse;
import com.querypilot.query.job.QueryJob;
import com.querypilot.query.job.QueryJobProcessor;
import com.querypilot.query.job.QueryJobRepository;
import com.querypilot.query.job.QueryJobStatus;
import com.querypilot.repository.QueryHistoryRepository;
import com.querypilot.service.PromptService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.http.converter.AbstractJacksonHttpMessageConverter;
import org.springframework.http.converter.HttpMessageConverter;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.test.context.support.WithMockUser;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerAdapter;
import tools.jackson.databind.json.JsonMapper;

import java.util.UUID;

import static com.querypilot.contract.ContractJson.parse;
import static com.querypilot.contract.ContractJson.strictlyEqual;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * M2 contract (objective 3): equivalent synchronous (V1) and asynchronous (job) query rows have
 * the same representation. End to end on H2: the same model-generated SQL runs through the real
 * V1 pipeline and through a real in-process query job; only the LLM client and prompt service are
 * mocked (no model call). Also pins the shared strategy: one Jackson 3 mapper instance writes both.
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class SyncAsyncResultEquivalenceTest {

    static final String ALICE = "alice@querypilot.test";
    static final String TYPED_SQL = "SELECT CAST(1 AS INTEGER) AS int_col, CAST(9007199254740993 AS BIGINT) AS bigint_col, "
            + "CAST(12.50 AS DECIMAL(10,2)) AS decimal_col, CAST(1.5 AS DOUBLE PRECISION) AS double_col, "
            + "TRUE AS bool_col, 'Alice' AS text_col, DATE '2026-01-02' AS date_col, DATE '1900-01-01' AS old_date_col, "
            + "TIMESTAMP '2026-01-02 03:04:05.123456' AS ts_col, "
            + "TIMESTAMP WITH TIME ZONE '2026-01-02 03:04:05.123456+00:00' AS tstz_col, TIME '03:04:05' AS time_col, "
            + "CAST(NULL AS DATE) AS null_col";

    @Autowired MockMvc mockMvc;
    @Autowired QueryJobRepository queryJobRepository;
    @Autowired QueryHistoryRepository queryHistoryRepository;
    @Autowired QueryJobProcessor queryJobProcessor;
    @Autowired RequestMappingHandlerAdapter handlerAdapter;
    @Autowired JsonMapper jsonMapper;
    @MockitoBean LLMClient llmClient;
    @MockitoBean PromptService promptService;

    @BeforeEach
    void stubModel() {
        when(promptService.buildPrompt(any())).thenReturn(PromptResponse.builder().prompt("fixture prompt").build());
        when(llmClient.generate(any())).thenReturn(LLMResponse.builder().content(TYPED_SQL).build());
    }

    @AfterEach
    void cleanUp() {
        queryJobRepository.deleteAll();
        queryHistoryRepository.deleteAll();
    }

    private JsonNode runAsyncAndFetchResult() throws Exception {
        MockHttpServletResponse accepted = mockMvc.perform(post("/api/v1/queries")
                .contentType(MediaType.APPLICATION_JSON).content("{\"question\":\"typed\"}")).andReturn().getResponse();
        assertThat(accepted.getStatus()).isEqualTo(202);
        UUID jobId = UUID.fromString(parse(accepted.getContentAsString()).path("data").path("jobId").asText());
        long deadline = System.currentTimeMillis() + 15_000;
        QueryJob job = queryJobRepository.findByJobId(jobId).orElseThrow();
        while (!job.getStatus().isTerminal() && System.currentTimeMillis() < deadline) {
            Thread.sleep(50);
            job = queryJobRepository.findByJobId(jobId).orElseThrow();
        }
        assertThat(job.getStatus()).as("async job status").isEqualTo(QueryJobStatus.COMPLETED);
        MockHttpServletResponse fetched = mockMvc.perform(get("/api/v1/queries/{id}", jobId)).andReturn().getResponse();
        assertThat(fetched.getStatus()).isEqualTo(200);
        return parse(fetched.getContentAsString()).path("data").path("result");
    }

    @Test
    @WithMockUser(username = ALICE)
    void same_sql_gives_the_same_row_representation_synchronously_and_asynchronously() throws Exception {
        MockHttpServletResponse v1 = mockMvc.perform(post("/api/v1/query/generate")
                .contentType(MediaType.APPLICATION_JSON).content("{\"question\":\"typed\"}")).andReturn().getResponse();
        assertThat(v1.getStatus()).isEqualTo(200);
        JsonNode sync = parse(v1.getContentAsString()).path("data");
        JsonNode async = runAsyncAndFetchResult();

        // executionTimeMs is measured per run and legitimately differs; everything else must be identical.
        for (String field : new String[] {"sql", "rowCount", "columns", "rows"}) {
            assertThat(strictlyEqual(sync.path(field), async.path(field)))
                    .as("field '%s'%n sync : %s%n async: %s", field, sync.path(field), async.path(field)).isTrue();
        }
        JsonNode row = sync.path("rows").path(0);
        assertThat(row.path("DATE_COL").asText()).isEqualTo("2026-01-02");
        assertThat(row.path("OLD_DATE_COL").asText()).isEqualTo("1900-01-01");
        assertThat(row.path("TS_COL").asText()).endsWith("+00:00");
        assertThat(row.path("TIME_COL").asText()).isEqualTo("03:04:05");
        assertThat(row.path("NULL_COL").isNull()).isTrue();
    }

    @Test
    void v1_and_job_results_are_written_by_one_and_the_same_jackson_3_mapper() {
        tools.jackson.databind.ObjectMapper mvcMapper = null;
        for (HttpMessageConverter<?> c : handlerAdapter.getMessageConverters()) {
            if (c.canWrite(java.util.LinkedHashMap.class, MediaType.APPLICATION_JSON)
                    && c instanceof AbstractJacksonHttpMessageConverter<?> j) {
                mvcMapper = j.getMapper();
                break;
            }
        }
        assertThat(mvcMapper).as("V1 writer is the Boot JsonMapper bean").isSameAs(jsonMapper);
        assertThat(ResultWriters.jobMapperOf(queryJobProcessor)).as("job writer is the Boot JsonMapper bean")
                .isSameAs(jsonMapper);
    }
}
