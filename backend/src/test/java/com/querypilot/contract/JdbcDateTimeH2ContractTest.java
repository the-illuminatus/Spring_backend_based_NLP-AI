package com.querypilot.contract;

import com.querypilot.client.PostgresDatabaseClient;
import com.querypilot.dto.response.QueryExecutionResult;
import com.querypilot.query.job.QueryJobProcessor;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerAdapter;

import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.stream.Stream;

import static com.querypilot.contract.JdbcDateTimePostgresContractTest.utcMillis;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * M2 contract: the same JDBC date/time rules on the H2 test database (application datasource,
 * production {@link PostgresDatabaseClient} bean). Documents where H2 differs from PostgreSQL:
 * {@code TIMESTAMP WITH TIME ZONE} is {@code OffsetDateTime} on H2 (microseconds, {@code Z}) but
 * {@code java.sql.Timestamp} on PostgreSQL (milliseconds, {@code +00:00}); that difference predates
 * Boot 4 and is identical on Boot 3.2.4.
 */
@SpringBootTest
@ActiveProfiles("test")
class JdbcDateTimeH2ContractTest {

    @Autowired RequestMappingHandlerAdapter handlerAdapter;
    @Autowired QueryJobProcessor queryJobProcessor;
    @Autowired PostgresDatabaseClient h2Client;

    private ResultWriters writers;

    @BeforeEach
    void setUp() {
        writers = new ResultWriters(handlerAdapter, queryJobProcessor);
    }

    static Stream<Arguments> cases() {
        return Stream.of(
                Arguments.of("date 2026-01-02", "DATE '2026-01-02'", "java.time.LocalDate", "\"2026-01-02\""),
                Arguments.of("date 2024-02-29 (leap day)", "DATE '2024-02-29'", "java.time.LocalDate", "\"2024-02-29\""),
                Arguments.of("date 1900-01-01", "DATE '1900-01-01'", "java.time.LocalDate", "\"1900-01-01\""),
                // DELIBERATE DEVIATIONS (evidence/h2-dates-*.txt): via java.sql.Date, H2 shifts dates
                // before the 1582 Gregorian cutover, identically on Boot 3.2.4 (e.g. 1500-01-01 ->
                // "1499-12-22"). Reading DATE as LocalDate returns the true calendar date.
                Arguments.of("date 0001-01-01 (DELIBERATE DEVIATION: Boot 3.2.4 on H2 wrote \"0001-01-02\")",
                        "DATE '0001-01-01'", "java.time.LocalDate", "\"0001-01-01\""),
                Arguments.of("date 1500-01-01 (DELIBERATE DEVIATION: Boot 3.2.4 on H2 wrote \"1499-12-22\")",
                        "DATE '1500-01-01'", "java.time.LocalDate", "\"1500-01-01\""),
                Arguments.of("date 1582-10-15 (DELIBERATE DEVIATION: Boot 3.2.4 on H2 wrote \"1582-10-04\")",
                        "DATE '1582-10-15'", "java.time.LocalDate", "\"1582-10-15\""),
                Arguments.of("date 9999-12-31", "DATE '9999-12-31'", "java.time.LocalDate", "\"9999-12-31\""),
                Arguments.of("date null", "CAST(NULL AS DATE)", "null", "null"),
                Arguments.of("timestamp(6)", "TIMESTAMP '2026-01-02 03:04:05.123456'", "java.sql.Timestamp",
                        utcMillis(LocalDateTime.of(2026, 1, 2, 3, 4, 5, 123_456_000))),
                Arguments.of("timestamp whole second", "TIMESTAMP '2026-01-02 03:04:05'", "java.sql.Timestamp",
                        utcMillis(LocalDateTime.of(2026, 1, 2, 3, 4, 5))),
                Arguments.of("timestamp with time zone (H2: OffsetDateTime, unchanged since 3.2.4)",
                        "TIMESTAMP WITH TIME ZONE '2026-01-02 03:04:05.123456+00:00'", "java.time.OffsetDateTime",
                        "\"2026-01-02T03:04:05.123456Z\""),
                Arguments.of("time", "TIME '03:04:05'", "java.sql.Time", "\"03:04:05\""));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("cases")
    void h2_value_keeps_the_boot_3_2_4_representation_in_v1_and_job_results(String label, String expression,
                                                                             String expectedType, String expectedJson) {
        QueryExecutionResult r = h2Client.execute("SELECT " + expression + " AS v");
        Object v = r.getRows().get(0).get(r.getColumns().get(0));
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("v", v);
        assertThat(v == null ? "null" : v.getClass().getName()).as("row value type").isEqualTo(expectedType);
        String v1 = writers.v1(m);
        assertThat(v1).as("V1 (synchronous) writer").isEqualTo("{\"v\":" + expectedJson + "}");
        assertThat(writers.job(m)).as("job (asynchronous) writer must equal V1 byte for byte").isEqualTo(v1);
    }
}
