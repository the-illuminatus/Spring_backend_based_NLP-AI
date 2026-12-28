package com.querypilot.contract;

import com.querypilot.client.PostgresDatabaseClient;
import com.querypilot.dto.response.QueryExecutionResponse;
import com.querypilot.dto.response.QueryExecutionResult;
import com.querypilot.query.job.QueryJobProcessor;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerAdapter;

import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * M2 contract (objective 6): JDBC date/time values from PostgreSQL, read-only on the approved
 * retained database {@code querypilot_s1} (see {@link ReadOnlyQuerypilotS1}). Rows are mapped by
 * the production {@link PostgresDatabaseClient}. Expected JSON is the Boot 3.2.4 representation
 * (reference run: {@code evidence/pg-type-matrix-3.2.4-reference.txt}); timestamp expectations are
 * derived from the 3.2.4 rule (wall clock read in the JVM zone, written in UTC, milliseconds,
 * {@code +00:00}) so the test can run under any JVM time zone. A date must never shift.
 * Skipped (not failed) when querypilot_s1 is unavailable.
 */
@SpringBootTest
@ActiveProfiles("test")
class JdbcDateTimePostgresContractTest {

    private static ReadOnlyQuerypilotS1 pg;

    @Autowired RequestMappingHandlerAdapter handlerAdapter;
    @Autowired QueryJobProcessor queryJobProcessor;

    private ResultWriters writers;
    private PostgresDatabaseClient client;

    @BeforeAll
    static void open() {
        pg = ReadOnlyQuerypilotS1.openOrNull();
    }

    @AfterAll
    static void close() throws Exception {
        if (pg != null) {
            pg.close();
        }
    }

    @BeforeEach
    void setUp() {
        assumeTrue(pg != null, () -> "querypilot_s1 unavailable: " + ReadOnlyQuerypilotS1.unavailableReason());
        writers = new ResultWriters(handlerAdapter, queryJobProcessor);
        client = new PostgresDatabaseClient(pg.jdbcTemplate());
    }

    /** The Boot 3.2.4 rule for a timestamp read as JVM-local wall clock. */
    static String utcMillis(LocalDateTime wallClock) {
        return "\"" + wallClock.atZone(ZoneId.systemDefault()).withZoneSameInstant(ZoneOffset.UTC)
                .format(DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS'+00:00'")) + "\"";
    }

    static Stream<Arguments> cases() {
        return Stream.of(
                Arguments.of("date 2026-01-02", "DATE '2026-01-02'", "java.time.LocalDate", "\"2026-01-02\""),
                Arguments.of("date 2024-02-29 (leap day)", "DATE '2024-02-29'", "java.time.LocalDate", "\"2024-02-29\""),
                Arguments.of("date 2026-12-31", "DATE '2026-12-31'", "java.time.LocalDate", "\"2026-12-31\""),
                Arguments.of("date 1900-01-01", "DATE '1900-01-01'", "java.time.LocalDate", "\"1900-01-01\""),
                Arguments.of("date 1500-01-01 (pre-Gregorian)", "DATE '1500-01-01'", "java.time.LocalDate", "\"1500-01-01\""),
                Arguments.of("date 0001-01-01", "DATE '0001-01-01'", "java.time.LocalDate", "\"0001-01-01\""),
                Arguments.of("date 2026-03-08 (US DST start)", "DATE '2026-03-08'", "java.time.LocalDate", "\"2026-03-08\""),
                Arguments.of("date 2026-09-06 (Chile DST gap at midnight)", "DATE '2026-09-06'", "java.time.LocalDate", "\"2026-09-06\""),
                Arguments.of("date 9999-12-31", "DATE '9999-12-31'", "java.time.LocalDate", "\"9999-12-31\""),
                Arguments.of("date 10000-01-01 (DELIBERATE DEVIATION: Boot 3.2.4 wrote \"0000-01-01\")",
                        "DATE '10000-01-01'", "java.time.LocalDate", "\"+10000-01-01\""),
                Arguments.of("date 0044-03-15 BC (DELIBERATE DEVIATION: Boot 3.2.4 wrote \"0044-03-15\", losing the era; ISO year -43 = 44 BC)",
                        "DATE '0044-03-15 BC'", "java.time.LocalDate", "\"-0043-03-15\""),
                Arguments.of("date infinity (DELIBERATE DEVIATION: Boot 3.2.4 wrote \"8994-08-17\"; now LocalDate.MAX, zone-independent)",
                        "DATE 'infinity'", "java.time.LocalDate", "\"+999999999-12-31\""),
                Arguments.of("date -infinity (DELIBERATE DEVIATION: Boot 3.2.4 wrote \"9055-12-03\"; now LocalDate.MIN, zone-independent)",
                        "DATE '-infinity'", "java.time.LocalDate", "\"-999999999-01-01\""),
                Arguments.of("date null", "CAST(NULL AS date)", "null", "null"),
                Arguments.of("timestamp(6)", "TIMESTAMP '2026-01-02 03:04:05.123456'", "java.sql.Timestamp",
                        utcMillis(LocalDateTime.of(2026, 1, 2, 3, 4, 5, 123_456_000))),
                Arguments.of("timestamp whole second", "TIMESTAMP '2026-01-02 03:04:05'", "java.sql.Timestamp",
                        utcMillis(LocalDateTime.of(2026, 1, 2, 3, 4, 5))),
                Arguments.of("timestamp 1999-12-31 23:59:59.999999", "TIMESTAMP '1999-12-31 23:59:59.999999'",
                        "java.sql.Timestamp", utcMillis(LocalDateTime.of(1999, 12, 31, 23, 59, 59, 999_999_000))),
                Arguments.of("timestamptz", "TIMESTAMP WITH TIME ZONE '2026-01-02 03:04:05.123456+00:00'",
                        "java.sql.Timestamp", "\"2026-01-02T03:04:05.123+00:00\""),
                Arguments.of("time", "TIME '03:04:05'", "java.sql.Time", "\"03:04:05\""),
                Arguments.of("numeric(10,2) (unchanged)", "CAST(12.50 AS numeric(10,2))", "java.math.BigDecimal", "12.50"),
                Arguments.of("bigint 2^53+1 (unchanged)", "CAST(9007199254740993 AS bigint)", "java.lang.Long",
                        "9007199254740993"));
    }

    private Object single(String expression) {
        QueryExecutionResult r = client.execute("SELECT " + expression + " AS v");
        return r.getRows().get(0).get("v");
    }

    private static Map<String, Object> wrap(Object v) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("v", v);
        return m;
    }

    @Test
    void connection_is_the_approved_database_and_read_only() throws Exception {
        assertThat(pg.scalar("SELECT current_database()")).isEqualTo("querypilot_s1");
        assertThat(pg.scalar("SHOW transaction_read_only")).isEqualTo("on");
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("cases")
    void value_keeps_the_boot_3_2_4_representation_in_v1_and_job_results(String label, String expression,
                                                                          String expectedType, String expectedJson) {
        Object v = single(expression);
        assertThat(v == null ? "null" : v.getClass().getName()).as("row value type").isEqualTo(expectedType);
        String v1 = writers.v1(wrap(v));
        assertThat(v1).as("V1 (synchronous) writer").isEqualTo("{\"v\":" + expectedJson + "}");
        assertThat(writers.job(wrap(v))).as("job (asynchronous) writer must equal V1 byte for byte").isEqualTo(v1);
    }

    @Test
    void whole_result_is_byte_identical_through_v1_and_job_writers() {
        QueryExecutionResult r = client.execute("SELECT DATE '2026-01-02' AS d, TIMESTAMP '2026-01-02 03:04:05.123456' AS ts, "
                + "TIMESTAMP WITH TIME ZONE '2026-01-02 03:04:05.123456+00:00' AS tstz, TIME '03:04:05' AS t, "
                + "CAST(12.50 AS numeric(10,2)) AS n, CAST(NULL AS date) AS nd");
        QueryExecutionResponse response = QueryExecutionResponse.builder().sql("SELECT …").executionTimeMs(3)
                .rowCount(r.getRows().size()).columns(r.getColumns()).rows(r.getRows()).build();
        String v1 = writers.v1(response);
        assertThat(writers.job(response)).isEqualTo(v1);
        assertThat(v1).contains("\"d\":\"2026-01-02\"", "\"tstz\":\"2026-01-02T03:04:05.123+00:00\"",
                "\"t\":\"03:04:05\"", "\"n\":12.50", "\"nd\":null");
    }

    @Test
    void stored_timestamp_columns_of_retained_data_keep_the_offset_format() {
        // Read-only: only timestamp columns of retained synthetic data, never other columns.
        List<String> sql = new ArrayList<>(List.of(
                "SELECT created_at AS v FROM users WHERE created_at IS NOT NULL ORDER BY created_at LIMIT 1",
                "SELECT completed_at AS v FROM query_job WHERE completed_at IS NOT NULL ORDER BY completed_at LIMIT 1",
                "SELECT executed_at AS v FROM query_history WHERE executed_at IS NOT NULL ORDER BY executed_at LIMIT 1"));
        for (String s : sql) {
            QueryExecutionResult r = client.execute(s);
            assumeTrue(!r.getRows().isEmpty(), "no retained row for: " + s);
            Object v = r.getRows().get(0).get("v");
            assertThat(v).isInstanceOf(java.sql.Timestamp.class);
            String v1 = writers.v1(wrap(v));
            assertThat(v1).matches("\\{\"v\":\"\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}\\.\\d{3}\\+00:00\"}");
            assertThat(writers.job(wrap(v))).isEqualTo(v1);
        }
    }
}
