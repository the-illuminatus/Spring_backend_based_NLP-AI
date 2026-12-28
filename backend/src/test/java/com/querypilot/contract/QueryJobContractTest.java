package com.querypilot.contract;

import com.fasterxml.jackson.databind.JsonNode;
import com.querypilot.client.LLMClient;
import com.querypilot.dto.response.QueryJobAcceptedResponse;
import com.querypilot.query.job.QueryJob;
import com.querypilot.query.job.QueryJobDispatcher;
import com.querypilot.query.job.QueryJobRepository;
import com.querypilot.query.job.QueryJobService;
import com.querypilot.query.job.QueryJobStatus;
import com.querypilot.service.QueryService;
import org.junit.jupiter.api.AfterEach;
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

import java.time.Duration;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static com.querypilot.contract.ContractJson.SERVER_TIMESTAMP;
import static com.querypilot.contract.ContractJson.assertJsonContentType;
import static com.querypilot.contract.ContractJson.assertMatchesGolden;
import static com.querypilot.contract.ContractJson.assertNoLocation;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * T-2: Boot 3.2.4 contract baseline for the asynchronous query job API
 * ({@code POST /api/v1/queries}, {@code GET /api/v1/queries/{id}}).
 *
 * <p>The real controller, {@link QueryJobService}, repository (H2), exception
 * handler and security chain run. {@link QueryJobDispatcher} is mocked, so no
 * job is ever processed and no model is called; {@link QueryService} and
 * {@link LLMClient} are mocked as a second guard. Jobs read back by GET are
 * seeded directly with fixed timestamps of at most microsecond precision, so
 * the H2 round trip cannot change them. {@link QueryJobService} is a spy only
 * so one test can return a fixed 202 payload.
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class QueryJobContractTest {

    private static final String ALICE = "alice@querypilot.test";
    private static final String BOB = "bob@querypilot.test";
    private static final LocalDateTime CREATED = LocalDateTime.of(2026, 1, 2, 3, 4, 5, 123_456_000);
    private static final LocalDateTime STARTED = LocalDateTime.of(2026, 1, 2, 3, 4, 6, 500_000_000);
    private static final LocalDateTime COMPLETED = LocalDateTime.of(2026, 1, 2, 3, 4, 7);
    private static final String RESULT_JSON = "{\"sql\":\"SELECT count(*) FROM customers\",\"executionTimeMs\":4,"
            + "\"rowCount\":1,\"columns\":[\"count\"],\"rows\":[{\"count\":42}]}";
    private static final String FAILURE_MESSAGE = "The query could not be processed. Please try again.";

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private QueryJobRepository queryJobRepository;

    @MockitoSpyBean
    private QueryJobService queryJobService;

    @MockitoBean
    private QueryJobDispatcher dispatcher;

    @MockitoBean
    private QueryService queryService;

    @MockitoBean
    private LLMClient llmClient;

    private LocalDateTime windowStart;
    private LocalDateTime windowEnd;

    @AfterEach
    void cleanUp() {
        queryJobRepository.deleteAll();
        verifyNoInteractions(queryService, llmClient);
    }

    private MockHttpServletResponse perform(RequestBuilder request) throws Exception {
        windowStart = LocalDateTime.now();
        MockHttpServletResponse response = mockMvc.perform(request).andReturn().getResponse();
        windowEnd = LocalDateTime.now();
        return response;
    }

    private static RequestBuilder submit(String jsonBody) {
        return post("/api/v1/queries").contentType(MediaType.APPLICATION_JSON).content(jsonBody);
    }

    private static RequestBuilder fetch(Object id) {
        return get("/api/v1/queries/{id}", id);
    }

    private QueryJob seed(String owner, QueryJobStatus status, LocalDateTime started, LocalDateTime completed,
                          String resultJson, String errorMessage) {
        return queryJobRepository.save(QueryJob.builder()
                .jobId(UUID.randomUUID())
                .userEmail(owner)
                .question("count the customers")
                .status(status)
                .createdAt(CREATED)
                .startedAt(started)
                .completedAt(completed)
                .resultJson(resultJson)
                .errorMessage(errorMessage)
                .build());
    }

    // -------------------------------------------------------------- submission

    @Test
    @WithMockUser(username = ALICE)
    void submit_returns_202_with_location_and_accepted_envelope() throws Exception {
        UUID jobId = UUID.fromString("3f8e0c2a-5b1d-4c7e-9a6f-0d2b4e6a8c10");
        doReturn(QueryJobAcceptedResponse.builder()
                .jobId(jobId)
                .status(QueryJobStatus.PENDING)
                .createdAt(LocalDateTime.of(2026, 1, 2, 3, 4, 5, 123_456_700))
                .statusUrl("/api/v1/queries/" + jobId)
                .build()).when(queryJobService).submit("count the customers");

        MockHttpServletResponse response = perform(submit("{\"question\":\"count the customers\"}"));

        assertThat(response.getStatus()).isEqualTo(202);
        assertJsonContentType(response);
        assertThat(response.getHeaderValues("Location")).containsExactly("/api/v1/queries/" + jobId);
        // QueryJobAcceptedResponse has no @JsonInclude; all four fields are present.
        assertMatchesGolden("job-accepted-202.json",
                Map.of("jobId", jobId.toString(), "createdAt", "2026-01-02T03:04:05.1234567"),
                response.getContentAsString(), windowStart, windowEnd);
    }

    @Test
    @WithMockUser(username = ALICE)
    void submit_with_the_real_service_persists_and_returns_unpersisted_createdAt() throws Exception {
        MockHttpServletResponse response = perform(submit("{\"question\":\"count the customers\"}"));

        assertThat(response.getStatus()).isEqualTo(202);
        QueryJob stored = queryJobRepository.findAll().stream().findFirst().orElseThrow();
        String jobId = stored.getJobId().toString();
        assertThat(stored.getUserEmail()).isEqualTo(ALICE);
        assertThat(stored.getStatus()).isEqualTo(QueryJobStatus.PENDING);
        verify(dispatcher).dispatch(eq(stored.getJobId()), eq("count the customers"));

        // Location, statusUrl and the stored job agree.
        assertThat(response.getHeaderValues("Location")).containsExactly("/api/v1/queries/" + jobId);
        JsonNode body = assertMatchesGolden("job-accepted-202.json",
                Map.of("jobId", jobId, "createdAt", SERVER_TIMESTAMP),
                response.getContentAsString(), windowStart, windowEnd);
        assertThat(body.at("/data/createdAt").textValue()).isEqualTo(SERVER_TIMESTAMP);

        // The 202 createdAt comes from the in-memory entity (JVM clock precision); the stored
        // value went through the database column. They differ by less than one microsecond.
        String acceptedCreatedAt = ContractJson.parse(response.getContentAsString()).at("/data/createdAt").textValue();
        Duration difference = Duration.between(stored.getCreatedAt(), LocalDateTime.parse(acceptedCreatedAt)).abs();
        assertThat(difference).isLessThan(Duration.ofNanos(1_000));
        System.out.printf("[contract-characterisation] 202 createdAt=%s stored createdAt=%s%n",
                acceptedCreatedAt, stored.getCreatedAt());

        // GET returns the stored value, formatted with ISO_LOCAL_DATE_TIME.
        MockHttpServletResponse get = perform(fetch(jobId));
        assertThat(ContractJson.parse(get.getContentAsString()).at("/data/createdAt").textValue())
                .isEqualTo(stored.getCreatedAt().format(DateTimeFormatter.ISO_LOCAL_DATE_TIME));
    }

    @Test
    @WithMockUser(username = ALICE)
    void submit_blank_missing_or_null_question_returns_validation_envelope() throws Exception {
        for (String body : List.of("{\"question\":\"   \"}", "{}", "{\"question\":null}")) {
            MockHttpServletResponse response = perform(submit(body));

            assertThat(response.getStatus()).as(body).isEqualTo(400);
            assertJsonContentType(response);
            assertNoLocation(response);
            assertMatchesGolden("validation-question-required-400.json", response.getContentAsString(), windowStart, windowEnd);
        }
        assertThat(queryJobRepository.count()).isZero();
        verify(dispatcher, never()).dispatch(any(), any());
    }

    @Test
    @WithMockUser(username = ALICE)
    void submit_malformed_json_returns_generic_500() throws Exception {
        MockHttpServletResponse response = perform(submit("{\"question\":"));

        assertThat(response.getStatus()).isEqualTo(500);
        assertJsonContentType(response);
        assertMatchesGolden("generic-error-500.json", response.getContentAsString(), windowStart, windowEnd);
        assertThat(queryJobRepository.count()).isZero();
    }

    @Test
    void submit_without_authentication_returns_401_envelope() throws Exception {
        MockHttpServletResponse response = perform(submit("{\"question\":\"count the customers\"}"));

        assertThat(response.getStatus()).isEqualTo(401);
        assertJsonContentType(response);
        assertMatchesGolden("unauthorized-401.json", response.getContentAsString(), windowStart, windowEnd);
        assertThat(queryJobRepository.count()).isZero();
    }

    // -------------------------------------------------------------- retrieval

    @Test
    @WithMockUser(username = ALICE)
    void get_pending_job_omits_unset_fields() throws Exception {
        QueryJob job = seed(ALICE, QueryJobStatus.PENDING, null, null, null, null);

        MockHttpServletResponse response = perform(fetch(job.getJobId()));

        assertThat(response.getStatus()).isEqualTo(200);
        assertJsonContentType(response);
        assertNoLocation(response);
        assertMatchesGolden("job-get-pending.json", Map.of("jobId", job.getJobId().toString()),
                response.getContentAsString(), windowStart, windowEnd);
    }

    @Test
    @WithMockUser(username = ALICE)
    void get_running_job_adds_startedAt_only() throws Exception {
        QueryJob job = seed(ALICE, QueryJobStatus.RUNNING, STARTED, null, null, null);

        MockHttpServletResponse response = perform(fetch(job.getJobId()));

        assertThat(response.getStatus()).isEqualTo(200);
        assertMatchesGolden("job-get-running.json", Map.of("jobId", job.getJobId().toString()),
                response.getContentAsString(), windowStart, windowEnd);
    }

    @Test
    @WithMockUser(username = ALICE)
    void get_completed_job_inlines_the_result_and_hides_any_error_message() throws Exception {
        // A stale error message on a COMPLETED job must not be exposed.
        QueryJob job = seed(ALICE, QueryJobStatus.COMPLETED, STARTED, COMPLETED, RESULT_JSON, "stale error");

        MockHttpServletResponse response = perform(fetch(job.getJobId()));

        assertThat(response.getStatus()).isEqualTo(200);
        JsonNode body = assertMatchesGolden("job-get-completed.json", Map.of("jobId", job.getJobId().toString()),
                response.getContentAsString(), windowStart, windowEnd);
        // @JsonRawValue: the result is an inline JSON object, not a quoted string.
        assertThat(body.at("/data/result").isObject()).isTrue();
    }

    @Test
    @WithMockUser(username = ALICE)
    void get_failed_job_exposes_the_error_message_and_hides_any_result() throws Exception {
        QueryJob job = seed(ALICE, QueryJobStatus.FAILED, STARTED, COMPLETED, RESULT_JSON, FAILURE_MESSAGE);

        MockHttpServletResponse response = perform(fetch(job.getJobId()));

        assertThat(response.getStatus()).isEqualTo(200);
        assertMatchesGolden("job-get-failed.json", Map.of("jobId", job.getJobId().toString()),
                response.getContentAsString(), windowStart, windowEnd);
    }

    @Test
    @WithMockUser(username = "ALICE@QueryPilot.test")
    void get_matches_the_owner_email_case_insensitively() throws Exception {
        QueryJob job = seed(ALICE, QueryJobStatus.PENDING, null, null, null, null);

        MockHttpServletResponse response = perform(fetch(job.getJobId()));

        assertThat(response.getStatus()).isEqualTo(200);
        assertMatchesGolden("job-get-pending.json", Map.of("jobId", job.getJobId().toString()),
                response.getContentAsString(), windowStart, windowEnd);
    }

    // ------------------------------------------------- not found / ownership

    @Test
    @WithMockUser(username = BOB)
    void missing_unowned_and_malformed_ids_are_indistinguishable_404s() throws Exception {
        QueryJob alicesJob = seed(ALICE, QueryJobStatus.COMPLETED, STARTED, COMPLETED, RESULT_JSON, null);

        MockHttpServletResponse unknown = perform(fetch(UUID.randomUUID()));
        JsonNode unknownBody = assertMatchesGolden("job-not-found-404.json", unknown.getContentAsString(), windowStart, windowEnd);
        MockHttpServletResponse unowned = perform(fetch(alicesJob.getJobId()));
        JsonNode unownedBody = assertMatchesGolden("job-not-found-404.json", unowned.getContentAsString(), windowStart, windowEnd);
        MockHttpServletResponse malformed = perform(fetch("not-a-uuid"));
        JsonNode malformedBody = assertMatchesGolden("job-not-found-404.json", malformed.getContentAsString(), windowStart, windowEnd);

        for (MockHttpServletResponse response : List.of(unknown, unowned, malformed)) {
            assertThat(response.getStatus()).isEqualTo(404);
            assertJsonContentType(response);
            assertNoLocation(response);
            assertThat(ContractJson.securityHeaders(response)).isEqualTo(ContractJson.securityHeaders(unknown));
        }
        // Identical apart from the server timestamp: no hint that Alice's job exists.
        assertThat(unownedBody).isEqualTo(unknownBody);
        assertThat(malformedBody).isEqualTo(unknownBody);
        assertThat(unowned.getContentAsString()).doesNotContain(alicesJob.getJobId().toString());
    }

    @Test
    void get_without_authentication_returns_401_envelope() throws Exception {
        QueryJob job = seed(ALICE, QueryJobStatus.COMPLETED, STARTED, COMPLETED, RESULT_JSON, null);

        MockHttpServletResponse response = perform(fetch(job.getJobId()));

        assertThat(response.getStatus()).isEqualTo(401);
        assertJsonContentType(response);
        assertMatchesGolden("unauthorized-401.json", response.getContentAsString(), windowStart, windowEnd);
    }

    // ------------------------------------------------- security headers (separate)

    @Test
    @WithMockUser(username = ALICE)
    void security_headers_baseline_for_job_responses() throws Exception {
        JsonNode expected = ContractJson.golden("security-headers.json", Map.of());
        QueryJob job = seed(ALICE, QueryJobStatus.PENDING, null, null, null, null);

        assertThat(ContractJson.securityHeaders(perform(submit("{\"question\":\"count the customers\"}")))).as("202").isEqualTo(expected);
        assertThat(ContractJson.securityHeaders(perform(fetch(job.getJobId())))).as("200").isEqualTo(expected);
        assertThat(ContractJson.securityHeaders(perform(fetch(UUID.randomUUID())))).as("404").isEqualTo(expected);
        assertThat(ContractJson.securityHeaders(perform(submit("{}")))).as("400").isEqualTo(expected);
    }
}
