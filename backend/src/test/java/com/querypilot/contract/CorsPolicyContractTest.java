package com.querypilot.contract;

import com.querypilot.client.LLMClient;
import com.querypilot.dto.request.QueryRequest;
import com.querypilot.dto.response.QueryExecutionResponse;
import com.querypilot.service.QueryService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.options;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * M2 contract (objective 7): CORS preflight and origin behaviour, per the documented policy
 * ({@code docs/architecture/cors-policy.md}, rules P1–P6) — "same-origin API, no cross-origin access", which is the
 * Boot 3.2.4 behaviour. MockMvc serves requests as {@code http://localhost} (port 80), so that is
 * the same origin here; every other origin, including another port, is cross-origin.
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class CorsPolicyContractTest {

    static final String UI = "http://localhost:4200";
    static final String OTHER = "https://evil.example";
    static final String OTHER_PORT = "http://localhost:8080";
    static final String SAME = "http://localhost";
    static final String ALICE = "alice@querypilot.test";
    static final String GENERATE = "/api/v1/query/generate";
    static final String LOGIN = "/api/v1/auth/login";
    static final String JOB = "/api/v1/queries/00000000-0000-4000-8000-000000000001";
    static final List<String> VARY = List.of("Origin", "Access-Control-Request-Method", "Access-Control-Request-Headers");

    @Autowired MockMvc mockMvc;
    @MockitoBean QueryService queryService;
    @MockitoBean LLMClient llmClient;

    @BeforeEach
    void stub() {
        QueryExecutionResponse ok = QueryExecutionResponse.builder().sql("SELECT 1").executionTimeMs(1).rowCount(0)
                .columns(new ArrayList<>(List.of("c"))).rows(new ArrayList<>()).build();
        when(queryService.executeQuery(any(QueryRequest.class))).thenReturn(ok);
        when(queryService.executeQuery(any(QueryRequest.class), any())).thenReturn(ok);
    }

    /** P1 + P2, checked on every response in this class. */
    static void assertCorsHeaderPolicy(MockHttpServletResponse r) {
        for (String name : r.getHeaderNames()) {
            assertThat(name.toLowerCase()).as("P1: no Access-Control-* response header").doesNotStartWith("access-control-");
        }
        assertThat(r.getHeaderValues("Vary")).as("P2: Vary").containsExactlyElementsOf(VARY);
    }

    static Stream<Arguments> crossOriginPreflights() {
        return Stream.of(
                Arguments.of("UI origin, POST, protected", UI, "POST", "authorization,content-type", GENERATE, false),
                Arguments.of("UI origin, POST, public login", UI, "POST", "content-type", LOGIN, false),
                Arguments.of("other origin, POST, protected", OTHER, "POST", "authorization,content-type", GENERATE, false),
                Arguments.of("other port, GET, job", OTHER_PORT, "GET", "authorization", JOB, false),
                Arguments.of("UI origin, DELETE, job", UI, "DELETE", null, JOB, false),
                Arguments.of("UI origin, PUT, protected", UI, "PUT", null, GENERATE, false),
                Arguments.of("UI origin, TRACE (P6), protected", UI, "TRACE", null, GENERATE, false),
                Arguments.of("other origin, TRACE (P6), public login", OTHER, "TRACE", null, LOGIN, false),
                Arguments.of("origin 'null', POST, protected", "null", "POST", null, GENERATE, false),
                Arguments.of("UI origin, POST, protected, AUTHENTICATED", UI, "POST", "authorization,content-type", GENERATE, true));
    }

    @ParameterizedTest(name = "P3 cross-origin preflight rejected: {0}")
    @MethodSource("crossOriginPreflights")
    void cross_origin_preflight_is_rejected_with_403(String label, String origin, String method, String headers,
                                                     String path, boolean authenticated) throws Exception {
        MockHttpServletRequestBuilder req = options(path).header("Origin", origin)
                .header("Access-Control-Request-Method", method);
        if (headers != null) {
            req.header("Access-Control-Request-Headers", headers);
        }
        if (authenticated) {
            req.with(user(ALICE));
        }
        MockHttpServletResponse r = mockMvc.perform(req).andReturn().getResponse();
        assertThat(r.getStatus()).isEqualTo(403);
        assertThat(r.getContentAsString()).isEqualTo("Invalid CORS request");
        assertCorsHeaderPolicy(r);
    }

    @Test
    void same_origin_preflight_is_answered_200_without_cors_headers() throws Exception {
        MockHttpServletResponse r = mockMvc.perform(options(GENERATE).header("Origin", SAME)
                .header("Access-Control-Request-Method", "POST")).andReturn().getResponse();
        assertThat(r.getStatus()).as("P4").isEqualTo(200);
        assertThat(r.getContentAsString()).isEmpty();
        assertCorsHeaderPolicy(r);
    }

    static Stream<Arguments> actualRequests() {
        return Stream.of(
                Arguments.of("authenticated V1 POST", 200, true, "POST", GENERATE, "{\"question\":\"x\"}"),
                Arguments.of("unauthenticated V1 POST", 401, false, "POST", GENERATE, "{\"question\":\"x\"}"),
                Arguments.of("public login, invalid body", 400, false, "POST", LOGIN, "{}"),
                Arguments.of("authenticated GET unknown job", 404, true, "GET", JOB, null),
                Arguments.of("unauthenticated OPTIONS without ACRM (not a preflight)", 401, false, "OPTIONS", GENERATE, null));
    }

    @ParameterizedTest(name = "P5 actual request unaffected by Origin: {0}")
    @MethodSource("actualRequests")
    void actual_requests_behave_the_same_with_or_without_origin(String label, int expectedStatus, boolean authenticated,
                                                                String method, String path, String body) throws Exception {
        for (String origin : new String[] {null, SAME, UI, OTHER}) {
            MockHttpServletRequestBuilder req = switch (method) {
                case "POST" -> post(path).contentType(MediaType.APPLICATION_JSON).content(body);
                case "GET" -> get(path);
                default -> options(path);
            };
            if (origin != null) {
                req.header("Origin", origin);
            }
            if (authenticated) {
                req.with(user(ALICE));
            }
            MockHttpServletResponse r = mockMvc.perform(req).andReturn().getResponse();
            assertThat(r.getStatus()).as("status with Origin=%s", origin).isEqualTo(expectedStatus);
            assertThat(r.getContentType()).as("JSON envelope with Origin=%s", origin).startsWith("application/json");
            assertCorsHeaderPolicy(r);
        }
    }
}
