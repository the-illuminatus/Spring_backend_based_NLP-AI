package com.querypilot.client;

import com.querypilot.dto.response.QueryExecutionResult;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.sql.ResultSetMetaData;
import java.sql.Types;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * PostgreSQL implementation of {@link DatabaseClient}, built on Spring's
 * {@link JdbcTemplate}. Execution failures are left to propagate as
 * {@link org.springframework.dao.DataAccessException} — translating them
 * into a safe, user-facing error is the responsibility of the caller.
 */
@Component
public class PostgresDatabaseClient implements DatabaseClient {

    private final JdbcTemplate jdbcTemplate;

    public PostgresDatabaseClient(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    @Override
    public QueryExecutionResult execute(String sql) {
        return jdbcTemplate.query(sql, rs -> {
            ResultSetMetaData metaData = rs.getMetaData();
            int columnCount = metaData.getColumnCount();

            List<String> columns = new ArrayList<>(columnCount);
            for (int i = 1; i <= columnCount; i++) {
                columns.add(metaData.getColumnLabel(i));
            }

            List<Map<String, Object>> rows = new ArrayList<>();
            while (rs.next()) {
                Map<String, Object> row = new LinkedHashMap<>(columnCount);
                for (int i = 1; i <= columnCount; i++) {
                    row.put(columns.get(i - 1), metaData.getColumnType(i) == Types.DATE
                            ? rs.getObject(i, LocalDate.class)
                            : toResultValue(rs.getObject(i)));
                }
                rows.add(row);
            }

            return QueryExecutionResult.builder().columns(columns).rows(rows).build();
        });
    }

    /*
     * M2 query-result contract for SQL DATE (C-B): a DATE column is read with
     * rs.getObject(i, LocalDate.class), the driver's own calendar-date mapping. It never passes
     * through java.util.Date or the JVM time zone, and every JSON writer prints a LocalDate as
     * yyyy-MM-dd (the Boot 3.2.4 contract). Reading it as java.sql.Date instead lets Jackson 3
     * write a UTC instant that names the previous day east of UTC, and makes H2 shift dates
     * before the 1582 Gregorian cutover.
     */

    /**
     * Defensive fallback for a {@link java.sql.Date} that arrives under a column type other than
     * {@link Types#DATE}: converted to the calendar date it represents. Other values unchanged.
     */
    static Object toResultValue(Object value) {
        if (value instanceof java.sql.Date date) {
            return date.toLocalDate();
        }
        return value;
    }
}
