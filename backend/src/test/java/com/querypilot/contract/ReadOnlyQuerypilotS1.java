package com.querypilot.contract;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.Properties;

/**
 * TEST SUPPORT: read-only access to the approved retained database {@code querypilot_s1}.
 * <ul>
 *   <li>URL is fixed to {@code jdbc:postgresql://localhost:5432/querypilot_s1}.</li>
 *   <li>Connection is opened with {@code readOnly=true}, {@code readOnlyMode=always},
 *       {@code autoCommit=false} and {@code setReadOnly(true)}.</li>
 *   <li>Refuses to proceed unless {@code current_database() = 'querypilot_s1'} and
 *       {@code transaction_read_only = on}.</li>
 *   <li>{@link #close()} always rolls back. Callers issue SELECT statements only.</li>
 *   <li>The password is read from {@code QP_PROBE_PG_PASSWORD} (a child-process copy of
 *       {@code SPRING_DATASOURCE_PASSWORD}, so Spring does not bind it to the H2 test
 *       datasource) and is never printed.</li>
 * </ul>
 */
final class ReadOnlyQuerypilotS1 implements AutoCloseable {

    static final String URL = "jdbc:postgresql://localhost:5432/querypilot_s1";
    static final String DATABASE = "querypilot_s1";

    private final Connection connection;

    private ReadOnlyQuerypilotS1(Connection connection) {
        this.connection = connection;
    }

    /** Returns null (and a reason via {@link #unavailableReason()}) when the database cannot be used. */
    static ReadOnlyQuerypilotS1 openOrNull() {
        String password = System.getenv("QP_PROBE_PG_PASSWORD");
        if (password == null || password.isEmpty()) {
            lastReason = "QP_PROBE_PG_PASSWORD not set";
            return null;
        }
        Properties props = new Properties();
        props.setProperty("user", System.getenv().getOrDefault("SPRING_DATASOURCE_USERNAME", "postgres"));
        props.setProperty("password", password);
        props.setProperty("readOnly", "true");
        props.setProperty("readOnlyMode", "always");
        props.setProperty("ApplicationName", "querypilot-m2-remediation-readonly-test");
        Connection c;
        try {
            c = DriverManager.getConnection(URL, props);
        } catch (Exception ex) {
            lastReason = "connection failed: " + ex.getClass().getSimpleName();
            return null;
        }
        try {
            c.setAutoCommit(false);
            c.setReadOnly(true);
            try (Statement st = c.createStatement()) {
                String db = scalar(st, "SELECT current_database()");
                String ro = scalar(st, "SHOW transaction_read_only");
                if (!DATABASE.equals(db) || !"on".equals(ro)) {
                    c.rollback();
                    c.close();
                    throw new IllegalStateException("Refusing: database=" + db + " read_only=" + ro);
                }
            }
            return new ReadOnlyQuerypilotS1(c);
        } catch (IllegalStateException ex) {
            throw ex;
        } catch (Exception ex) {
            lastReason = "guard check failed: " + ex.getClass().getSimpleName();
            try {
                c.close();
            } catch (Exception ignored) {
                // best effort
            }
            return null;
        }
    }

    private static volatile String lastReason = "";

    static String unavailableReason() {
        return lastReason;
    }

    private static String scalar(Statement st, String sql) throws Exception {
        try (ResultSet rs = st.executeQuery(sql)) {
            rs.next();
            return rs.getString(1);
        }
    }

    String scalar(String sql) throws Exception {
        try (Statement st = connection.createStatement()) {
            return scalar(st, sql);
        }
    }

    String driverVersion() throws Exception {
        return connection.getMetaData().getDriverName() + " " + connection.getMetaData().getDriverVersion();
    }

    /** A JdbcTemplate over the single read-only connection (never closes it). */
    JdbcTemplate jdbcTemplate() {
        return new JdbcTemplate(new SingleConnectionDataSource(connection, true));
    }

    Connection connection() {
        return connection;
    }

    @Override
    public void close() throws Exception {
        try {
            connection.rollback();
        } finally {
            connection.close();
        }
    }
}
