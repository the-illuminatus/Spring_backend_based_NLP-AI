package com.querypilot.rag;

import com.querypilot.config.RagProperties;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import org.springframework.util.StringUtils;

import java.sql.Driver;
import java.sql.DriverManager;
import java.sql.DriverPropertyInfo;
import java.sql.SQLException;
import java.util.Locale;
import java.util.Properties;

/**
 * Checks the settings of the knowledge database and opens the pool for it. The pool is never a Spring
 * bean: Spring Boot creates the operational {@code DataSource} only if no other one exists, so a second
 * one could take its place.
 * <p>
 * Error messages name the setting, never its value, because a JDBC URL can contain credentials.
 */
final class PgConnectionPool {

    private static final String PREFIX = "querypilot.rag.postgres.";

    private static final int MAX_CONNECTIONS = 3;
    private static final int CONNECTION_TIMEOUT_MS = 3_000;
    /** The shortest time Hikari allows. */
    private static final int IDLE_TIMEOUT_MS = 10_000;
    private static final int CONNECT_TIMEOUT_SECONDS = 3;
    private static final int SOCKET_TIMEOUT_SECONDS = 10;

    private PgConnectionPool() {
    }

    /** Opens no connection, so the application starts while the knowledge database is down. */
    static HikariDataSource open(RagProperties.Postgres settings, String operationalUrl, String operationalUsername) {
        require(settings.getUrl(), "url");
        require(settings.getUsername(), "username");
        require(settings.getPassword(), "password");
        checkUrl(settings.getUrl(), operationalUrl, operationalUsername);

        HikariConfig config = new HikariConfig();
        config.setPoolName("rag-knowledge");
        // Not setJdbcUrl: with a URL, Hikari copies its timeout to DriverManager.setLoginTimeout, which is
        // global and would also change the operational pool. This class keeps the timeout to itself.
        config.setDataSourceClassName("org.postgresql.ds.PGSimpleDataSource");
        config.addDataSourceProperty("url", settings.getUrl());
        config.addDataSourceProperty("connectTimeout", CONNECT_TIMEOUT_SECONDS);
        config.addDataSourceProperty("socketTimeout", SOCKET_TIMEOUT_SECONDS);
        config.setUsername(settings.getUsername());
        config.setPassword(settings.getPassword());
        config.setMaximumPoolSize(MAX_CONNECTIONS);
        config.setMinimumIdle(0);
        config.setIdleTimeout(IDLE_TIMEOUT_MS);
        config.setConnectionTimeout(CONNECTION_TIMEOUT_MS);
        config.setInitializationFailTimeout(-1);
        return new HikariDataSource(config);
    }

    private static void checkUrl(String url, String operationalUrl, String operationalUsername) {
        Database knowledge = Database.of(url, null);
        if (knowledge == null) {
            throw new IllegalStateException(PREFIX + "url must be a valid jdbc:postgresql: URL");
        }
        if (knowledge.hasCredentials()) {
            throw new IllegalStateException(PREFIX + "url must not contain a user or password; use "
                    + PREFIX + "username and " + PREFIX + "password");
        }
        // Timeouts in the URL would replace the short ones set above.
        if (url.contains("connectTimeout=") || url.contains("socketTimeout=")) {
            throw new IllegalStateException(PREFIX + "url must not set connectTimeout or socketTimeout");
        }
        if (!StringUtils.hasText(knowledge.name())) {
            throw new IllegalStateException(PREFIX + "url must name a database");
        }
        Database operational = Database.of(operationalUrl, operationalUsername);
        if (operational == null || !knowledge.name().equals(operational.name())) {
            return;
        }
        // One server can have several names and addresses, so an equal database name is refused even if
        // the servers look different.
        throw new IllegalStateException(knowledge.server().equals(operational.server())
                ? PREFIX + "url points to the operational database (spring.datasource.url); the knowledge "
                        + "store must be a separate database"
                : PREFIX + "url uses the same database name as spring.datasource.url; the knowledge store "
                        + "must have a different name, even on another server");
    }

    private static void require(String value, String name) {
        if (!StringUtils.hasText(value)) {
            throw new IllegalStateException(PREFIX + name + " must be set when querypilot.rag.store=postgres");
        }
    }

    /** What a PostgreSQL URL points to, as the driver itself reads it. */
    private record Database(String server, String name, boolean hasCredentials) {

        /** @return {@code null} if this is not a PostgreSQL URL, such as H2 in tests */
        static Database of(String url, String username) {
            if (url == null || !url.startsWith("jdbc:postgresql:")) {
                return null;
            }
            String host = null;
            String port = null;
            String name = null;
            boolean credentials = false;
            try {
                Driver driver = DriverManager.getDriver(url);
                for (DriverPropertyInfo property : driver.getPropertyInfo(url, new Properties())) {
                    switch (property.name) {
                        case "PGHOST" -> host = property.value;
                        case "PGPORT" -> port = property.value;
                        case "PGDBNAME" -> name = property.value;
                        case "user", "password" -> credentials |= property.value != null;
                        default -> { }
                    }
                }
            } catch (SQLException ex) {
                return null; // the driver cannot read the URL; its message could repeat it
            }
            // PostgreSQL uses the user name when the URL has no database name.
            return new Database(server(host, port), name != null ? name : username, credentials);
        }

        private static String server(String host, String port) {
            String normalised = host == null ? "localhost" : host.toLowerCase(Locale.ROOT);
            if (normalised.equals("127.0.0.1") || normalised.equals("::1") || normalised.equals("[::1]")) {
                normalised = "localhost";
            }
            return normalised + ":" + port;
        }
    }
}
