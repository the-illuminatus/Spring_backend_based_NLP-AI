package com.querypilot.contract;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.ActiveProfiles;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * M2 contract (objective 7, P2/P3/P4/P6) against the REAL embedded server on a random local port
 * (MockMvc bypasses Tomcat). Unauthenticated requests only; no token is created or stored.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
class CorsAndTraceEmbeddedServerTest {

    @LocalServerPort int port;

    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    private String base;

    @BeforeEach
    void setUp() {
        base = "http://localhost:" + port;
    }

    private HttpResponse<String> send(String method, String path, Map<String, String> headers) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(base + path)).timeout(Duration.ofSeconds(10))
                .method(method, HttpRequest.BodyPublishers.noBody());
        headers.forEach(b::header);
        return http.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    private static void assertNoCorsGrant(HttpResponse<String> r) {
        for (String name : r.headers().map().keySet()) {
            assertThat(name.toLowerCase()).as("P1").doesNotStartWith("access-control-");
        }
    }

    private static List<String> vary(HttpResponse<String> r) {
        return r.headers().allValues("Vary").stream()
                .flatMap(v -> java.util.Arrays.stream(v.split(","))).map(String::trim).toList();
    }

    @Test
    void cross_origin_preflight_is_rejected_by_the_real_server() throws Exception {
        HttpResponse<String> r = send("OPTIONS", "/api/v1/query/generate", Map.of("Origin", "http://localhost:4200",
                "Access-Control-Request-Method", "POST", "Access-Control-Request-Headers", "authorization,content-type"));
        assertThat(r.statusCode()).isEqualTo(403);
        assertThat(r.body()).isEqualTo("Invalid CORS request");
        assertNoCorsGrant(r);
        assertThat(vary(r)).containsExactly("Origin", "Access-Control-Request-Method", "Access-Control-Request-Headers");
    }

    @Test
    void preflight_asking_for_trace_is_rejected_by_the_real_server() throws Exception {
        HttpResponse<String> r = send("OPTIONS", "/api/v1/query/generate", Map.of("Origin", "http://localhost:4200",
                "Access-Control-Request-Method", "TRACE"));
        assertThat(r.statusCode()).isEqualTo(403);
        assertNoCorsGrant(r);
    }

    @Test
    void same_origin_preflight_is_200_on_the_real_server() throws Exception {
        HttpResponse<String> r = send("OPTIONS", "/api/v1/query/generate", Map.of("Origin", base,
                "Access-Control-Request-Method", "POST"));
        assertThat(r.statusCode()).isEqualTo(200);
        assertNoCorsGrant(r);
        assertThat(vary(r)).containsExactly("Origin", "Access-Control-Request-Method", "Access-Control-Request-Headers");
    }

    @Test
    void cross_origin_actual_request_gets_no_cors_grant_on_the_real_server() throws Exception {
        HttpResponse<String> r = send("GET", "/api/v1/queries/00000000-0000-4000-8000-000000000001",
                Map.of("Origin", "https://evil.example"));
        assertThat(r.statusCode()).isEqualTo(401);
        assertNoCorsGrant(r);
        assertThat(vary(r)).containsExactly("Origin", "Access-Control-Request-Method", "Access-Control-Request-Headers");
    }

    /**
     * P6 on the real server. The HTTP TRACE method is refused before any handler (Boot 3.2.4: 400
     * with an empty body; Boot 4.2.1: 401 JSON envelope; see finding C-G, evidence/trace-*.txt),
     * nothing is echoed, and the container's Allow header never offers TRACE. The exact refusal
     * status is deliberately not pinned here: it is a separate finding, not part of this policy.
     */
    @Test
    void http_trace_method_is_refused_by_the_real_server_and_echoes_nothing() throws Exception {
        for (Map<String, String> headers : List.of(Map.of("X-Probe-Echo", "must-not-be-echoed"),
                Map.of("Origin", "http://localhost:4200", "X-Probe-Echo", "must-not-be-echoed"))) {
            HttpResponse<String> r = send("TRACE", "/api/v1/query/generate", headers);
            assertThat(r.statusCode()).as("TRACE is refused").isBetween(400, 499);
            assertThat(r.body()).doesNotContain("must-not-be-echoed");
            assertThat(String.join(",", r.headers().allValues("Allow")).toUpperCase()).doesNotContain("TRACE");
            assertNoCorsGrant(r);
        }
    }
}
