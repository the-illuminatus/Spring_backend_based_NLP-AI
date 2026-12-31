package com.querypilot.contract;

import com.querypilot.client.LLMClient;
import com.querypilot.constant.ApplicationConstants;
import com.querypilot.dto.request.QueryRequest;
import com.querypilot.dto.response.QueryExecutionResponse;
import com.querypilot.query.job.ClaimedJobFailedException;
import com.querypilot.query.job.QueryJob;
import com.querypilot.query.job.QueryJobProcessor;
import com.querypilot.query.job.QueryJobRepository;
import com.querypilot.query.job.QueryJobStatus;
import com.querypilot.service.QueryService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.test.context.support.WithMockUser;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

/**
 * M2 contract (objective 4): HISTORICAL stored job results versus NEWLY generated ones.
 * <ul>
 *   <li>Historical = {@code result_json} text already in the database. It is served verbatim and
 *       never rewritten, re-serialised or migrated: not on read, not on duplicate delivery.</li>
 *   <li>New = text written by the current job writer. For the date/timestamp/decimal values the
 *       JDBC client produces, it must be byte-identical to the historical Boot 3.2.4 text.</li>
 * </ul>
 * The {@code LEGACY_3_2_4} constant is verified on the Boot 3.2.4 reference copy by the same test.
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class HistoricalJobResultCompatibilityTest {

    static final String ALICE = "alice@querypilot.test";

    /** Exactly what the Boot 3.2.4 job writer stored for the rows built by {@link #rowsAsJdbcReturnsThem()}. */
    static final String LEGACY_3_2_4 = "{\"sql\":\"SELECT d, ts, n FROM t\",\"executionTimeMs\":3,\"rowCount\":1,"
            + "\"columns\":[\"d\",\"ts\",\"n\"],\"rows\":[{\"d\":\"2026-01-02\",\"ts\":\"2026-01-02T03:04:05.123+00:00\","
            + "\"n\":12.50}]}";
    /** A format never written by a deployed job writer (unremediated Boot 4.2.1 V1 style): proves no rewrite. */
    static final String UNREMEDIATED_4_2_1_STYLE = "{\"sql\":\"SELECT d, ts, n FROM t\",\"executionTimeMs\":3,\"rowCount\":1,"
            + "\"columns\":[\"d\",\"ts\",\"n\"],\"rows\":[{\"d\":\"2026-01-01T18:30:00.000Z\","
            + "\"ts\":\"2026-01-02T03:04:05.123Z\",\"n\":12.50}]}";
    /** Arbitrary whitespace and key order: proves the text is not normalised. */
    static final String HAND_FORMATTED = "{ \"rows\" : [ { \"n\" : 12.50 } ], \"sql\" : \"SELECT n\" }";

    @Autowired MockMvc mockMvc;
    @Autowired QueryJobRepository queryJobRepository;
    @Autowired QueryJobProcessor queryJobProcessor;
    @MockitoBean QueryService queryService;
    @MockitoBean LLMClient llmClient;

    @AfterEach
    void cleanUp() {
        queryJobRepository.deleteAll();
    }

    /** The value types the JDBC client hands to the writers in THIS build for DATE, TIMESTAMP, NUMERIC. */
    static Object dateValue() {
        return LocalDate.of(2026, 1, 2);
    }

    static QueryExecutionResponse rowsAsJdbcReturnsThem() {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("d", dateValue());
        row.put("ts", Timestamp.from(Instant.parse("2026-01-02T03:04:05.123456Z")));
        row.put("n", new BigDecimal("12.50"));
        List<Map<String, Object>> rows = new ArrayList<>();
        rows.add(row);
        return QueryExecutionResponse.builder().sql("SELECT d, ts, n FROM t").executionTimeMs(3).rowCount(1)
                .columns(new ArrayList<>(List.of("d", "ts", "n"))).rows(rows).build();
    }

    private QueryJob seed(QueryJobStatus status, String resultJson) {
        LocalDateTime t = LocalDateTime.of(2026, 1, 2, 3, 4, 5);
        return queryJobRepository.save(QueryJob.builder().jobId(UUID.randomUUID()).userEmail(ALICE).question("q")
                .status(status).createdAt(t).startedAt(status == QueryJobStatus.PENDING ? null : t)
                .completedAt(status == QueryJobStatus.COMPLETED ? t : null).resultJson(resultJson).build());
    }

    private String stored(UUID jobId) {
        return queryJobRepository.findByJobId(jobId).orElseThrow().getResultJson();
    }

    @Test
    @WithMockUser(username = ALICE)
    void historical_results_are_served_verbatim_and_never_rewritten_on_read() throws Exception {
        for (String historical : List.of(LEGACY_3_2_4, UNREMEDIATED_4_2_1_STYLE, HAND_FORMATTED)) {
            QueryJob job = seed(QueryJobStatus.COMPLETED, historical);
            MockHttpServletResponse r = mockMvc.perform(get("/api/v1/queries/{id}", job.getJobId()))
                    .andReturn().getResponse();
            assertThat(r.getStatus()).isEqualTo(200);
            assertThat(r.getContentAsString()).as("served verbatim").contains("\"result\":" + historical + "}");
            assertThat(stored(job.getJobId())).as("stored text unchanged after GET").isEqualTo(historical);
        }
    }

    @Test
    void historical_results_are_not_rewritten_by_a_duplicate_delivery() {
        QueryJob job = seed(QueryJobStatus.COMPLETED, UNREMEDIATED_4_2_1_STYLE);
        queryJobProcessor.process(job.getJobId(), "q");
        assertThat(stored(job.getJobId())).isEqualTo(UNREMEDIATED_4_2_1_STYLE);
        verify(queryService, never()).executeQuery(any(QueryRequest.class), anyString());
    }

    @Test
    void a_newly_generated_result_is_byte_identical_to_the_historical_boot_3_2_4_text() {
        when(queryService.executeQuery(any(QueryRequest.class), anyString())).thenReturn(rowsAsJdbcReturnsThem());
        QueryJob job = seed(QueryJobStatus.PENDING, null);
        queryJobProcessor.process(job.getJobId(), "q");
        QueryJob after = queryJobRepository.findByJobId(job.getJobId()).orElseThrow();
        assertThat(after.getStatus()).isEqualTo(QueryJobStatus.COMPLETED);
        assertThat(after.getResultJson()).as("NEW result text").isEqualTo(LEGACY_3_2_4);
    }

    /**
     * A result the writer cannot serialise still fails with the pre-existing
     * IllegalStateException("Failed to serialize query result"): swapping the writer must not change
     * that. Since JOB-1 the worker that claimed the job also ends it: the job becomes FAILED with the
     * safe message (it used to be left RUNNING) and process() throws ClaimedJobFailedException with
     * the original exception as its cause.
     */
    @Test
    void unserialisable_result_fails_the_claimed_job_and_keeps_the_original_cause() {
        // A self-referencing value: Jackson 2 fails with "Infinite recursion", Jackson 3 with its
        // nesting-depth constraint. (An empty bean is NOT used: Boot 4's Jackson 3 writes it as {}
        // where Jackson 2 failed; see the report, compatibility notes.)
        Map<String, Object> selfReferencing = new LinkedHashMap<>();
        selfReferencing.put("self", selfReferencing);
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("x", selfReferencing);
        List<Map<String, Object>> rows = new ArrayList<>();
        rows.add(row);
        when(queryService.executeQuery(any(QueryRequest.class), anyString())).thenReturn(QueryExecutionResponse.builder()
                .sql("SELECT x").executionTimeMs(1).rowCount(1).columns(new ArrayList<>(List.of("x"))).rows(rows).build());
        QueryJob job = seed(QueryJobStatus.PENDING, null);
        Throwable thrown = org.assertj.core.api.Assertions.catchThrowable(
                () -> queryJobProcessor.process(job.getJobId(), "q"));
        assertThat(thrown).isInstanceOf(ClaimedJobFailedException.class);
        assertThat(thrown.getCause()).isInstanceOf(IllegalStateException.class).hasMessage("Failed to serialize query result");
        QueryJob after = queryJobRepository.findByJobId(job.getJobId()).orElseThrow();
        assertThat(after.getStatus()).isEqualTo(QueryJobStatus.FAILED);
        assertThat(after.getErrorMessage()).isEqualTo(ApplicationConstants.QUERY_JOB_PROCESSING_FAILED_MESSAGE);
        assertThat(after.getResultJson()).isNull();
    }
}
