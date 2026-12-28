package com.querypilot.contract;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.querypilot.dto.response.ApiResponse;
import com.querypilot.dto.response.QueryJobResponse;
import com.querypilot.query.job.QueryJobStatus;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.http.converter.HttpMessageConverter;
import org.springframework.mock.http.MockHttpOutputMessage;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerAdapter;

import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * T-3: how the Boot 3.2.4 application serialises the API's date/time values.
 *
 * <p>Two writers produce API JSON and both are checked:
 * <ol>
 *   <li>the application's {@link ObjectMapper} bean, which the 401/403 security
 *       handlers call directly and {@code QueryJobProcessor} uses for the stored
 *       job result;</li>
 *   <li>the Spring MVC JSON message converter used for controller and
 *       {@code @RestControllerAdvice} responses, found by capability rather than
 *       by class name.</li>
 * </ol>
 * On Boot 3.2.4 both are expected to agree; after the Boot 4 migration they are
 * different Jackson generations, which is why both are pinned here.
 *
 * <p>Expected strings follow {@code DateTimeFormatter.ISO_LOCAL_DATE_TIME}
 * (seconds always written, 0–9 fraction digits with trailing zeros removed, no
 * offset), which the analysis identified from Boot 3.2.4's configuration and
 * jackson-datatype-jsr310 2.15.4. The {@code java.sql.Timestamp} case was
 * captured by the discovery run.
 */
@SpringBootTest
@ActiveProfiles("test")
class TimestampSerializationContractTest {

    private static final UUID JOB_ID = UUID.fromString("00000000-0000-0000-0000-0000000000aa");

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private RequestMappingHandlerAdapter handlerAdapter;

    static Stream<Arguments> localDateTimeCases() {
        return Stream.of(
                Arguments.of(LocalDateTime.of(2026, 1, 2, 3, 4, 0, 0), "2026-01-02T03:04:00"),
                Arguments.of(LocalDateTime.of(2026, 1, 2, 3, 4, 5, 0), "2026-01-02T03:04:05"),
                Arguments.of(LocalDateTime.of(2026, 1, 2, 3, 4, 5, 100), "2026-01-02T03:04:05.0000001"),
                Arguments.of(LocalDateTime.of(2026, 1, 2, 3, 4, 5, 120_000_000), "2026-01-02T03:04:05.12"),
                Arguments.of(LocalDateTime.of(2026, 1, 2, 3, 4, 5, 123_000_000), "2026-01-02T03:04:05.123"),
                Arguments.of(LocalDateTime.of(2026, 1, 2, 3, 4, 5, 123_456_000), "2026-01-02T03:04:05.123456"),
                Arguments.of(LocalDateTime.of(2026, 1, 2, 3, 4, 5, 123_456_700), "2026-01-02T03:04:05.1234567"),
                Arguments.of(LocalDateTime.of(2026, 1, 2, 3, 4, 5, 123_456_789), "2026-01-02T03:04:05.123456789"));
    }

    private static QueryJobResponse job(LocalDateTime createdAt) {
        return QueryJobResponse.builder().jobId(JOB_ID).status(QueryJobStatus.PENDING).question("q")
                .createdAt(createdAt).build();
    }

    private String viaObjectMapperBean(Object value) throws Exception {
        return objectMapper.writeValueAsString(value);
    }

    @SuppressWarnings("unchecked")
    private String viaMvcConverter(Object value) throws Exception {
        for (HttpMessageConverter<?> converter : handlerAdapter.getMessageConverters()) {
            if (converter.canWrite(value.getClass(), MediaType.APPLICATION_JSON)) {
                MockHttpOutputMessage output = new MockHttpOutputMessage();
                ((HttpMessageConverter<Object>) converter).write(value, MediaType.APPLICATION_JSON, output);
                return output.getBodyAsString(StandardCharsets.UTF_8);
            }
        }
        throw new AssertionError("No MVC converter writes " + value.getClass() + " as application/json");
    }

    @ParameterizedTest(name = "{0} -> {1}")
    @MethodSource("localDateTimeCases")
    void local_date_time_is_written_as_iso_local_date_time_by_both_writers(LocalDateTime value, String expected)
            throws Exception {
        for (String json : new String[] {viaObjectMapperBean(job(value)), viaMvcConverter(job(value))}) {
            assertThat(ContractJson.parse(json).at("/createdAt").textValue()).isEqualTo(expected);
            assertThat(expected).matches(ContractJson.ISO_LOCAL_DATE_TIME);
        }
    }

    @Test
    void envelope_with_fixed_timestamps_matches_golden_for_both_writers() throws Exception {
        ApiResponse<QueryJobResponse> envelope = ApiResponse.<QueryJobResponse>builder()
                .success(true)
                .message("Request processed successfully.")
                .data(job(LocalDateTime.of(2026, 1, 2, 3, 4, 5, 123_456_700)))
                .timestamp(LocalDateTime.of(2026, 1, 2, 3, 4, 5))
                .build();
        var expected = ContractJson.golden("timestamp-envelope.json", Map.of());

        // Exact equality: no placeholder; NON_NULL omits startedAt, completedAt, errorMessage, result.
        assertThat(ContractJson.parse(viaObjectMapperBean(envelope))).isEqualTo(expected);
        assertThat(ContractJson.parse(viaMvcConverter(envelope))).isEqualTo(expected);
    }

    @Test
    void error_envelope_omits_data_for_both_writers() throws Exception {
        ApiResponse<Void> error = ApiResponse.<Void>builder().success(false).message("m")
                .timestamp(LocalDateTime.of(2026, 1, 2, 3, 4, 5, 6_000)).build();
        String expected = "{\"success\":false,\"message\":\"m\",\"timestamp\":\"2026-01-02T03:04:05.000006\"}";

        assertThat(ContractJson.parse(viaObjectMapperBean(error))).isEqualTo(ContractJson.parse(expected));
        assertThat(ContractJson.parse(viaMvcConverter(error))).isEqualTo(ContractJson.parse(expected));
    }

    @Test
    void sql_timestamp_row_value_is_written_in_utc_with_millisecond_precision() throws Exception {
        // Captured on Boot 3.2.4 (discovery run): java.sql.Timestamp -> UTC, milliseconds, "+00:00".
        Map<String, Object> row = Map.of("ts", Timestamp.from(Instant.parse("2026-01-02T03:04:05.123456789Z")));

        assertThat(ContractJson.parse(viaObjectMapperBean(row)).at("/ts").textValue())
                .isEqualTo("2026-01-02T03:04:05.123+00:00");
        assertThat(ContractJson.parse(viaMvcConverter(row)).at("/ts").textValue())
                .isEqualTo("2026-01-02T03:04:05.123+00:00");
    }
}
