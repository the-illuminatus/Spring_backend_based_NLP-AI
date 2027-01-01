package com.querypilot.rag;

import com.querypilot.config.RagProperties;

import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * TEST SUPPORT: a real PostgreSQL with pgvector, set up with the scripts in {@code backend/db/rag}. Tests
 * that use it run only if {@value #URL} is set; it must be a test database, without user or password.
 * <p>
 * Every test stores its vectors under its own model name and deletes only those.
 */
final class PgVectorTestDatabase {

    static final String URL = "RAG_PG_URL";

    private static final String RUN = "it-" + UUID.randomUUID();
    private static int models;

    private PgVectorTestDatabase() {
    }

    static synchronized String newModel() {
        return RUN + "-" + ++models;
    }

    static RagProperties properties(String model) {
        RagProperties properties = new RagProperties();
        properties.setEmbeddingModel(model);
        properties.setStore(RagProperties.Store.POSTGRES);
        properties.getPostgres().setUrl(url());
        properties.getPostgres().setUsername("qp_rag_app");
        properties.getPostgres().setPassword(appPassword());
        return properties;
    }

    static String url() {
        return System.getenv(URL);
    }

    static String appPassword() {
        return System.getenv("RAG_PG_APP_PASSWORD");
    }

    static Connection asApp() throws SQLException {
        return DriverManager.getConnection(url(), "qp_rag_app", appPassword());
    }

    static Connection asOwner() throws SQLException {
        return DriverManager.getConnection(url(), "qp_rag_owner", System.getenv("RAG_PG_OWNER_PASSWORD"));
    }

    static int rows(String model) throws SQLException {
        try (Connection connection = asOwner();
             PreparedStatement count = connection.prepareStatement(
                     "SELECT count(*) FROM knowledge_embedding WHERE profile = ?")) {
            count.setString(1, model + ":768");
            try (ResultSet result = count.executeQuery()) {
                result.next();
                return result.getInt(1);
            }
        }
    }

    static void deleteRowsOfThisRun() throws SQLException {
        try (Connection connection = asOwner();
             PreparedStatement delete = connection.prepareStatement(
                     "DELETE FROM knowledge_embedding WHERE starts_with(profile, ?)")) {
            delete.setString(1, RUN);
            delete.executeUpdate();
        }
    }

    /** A TCP proxy in front of the database, so that a test can really cut the connections. */
    static final class Proxy implements AutoCloseable {

        private final URI target = URI.create(PgVectorTestDatabase.url().substring("jdbc:".length()));
        private final ServerSocket server;
        private final Set<Socket> sockets = ConcurrentHashMap.newKeySet();
        private volatile boolean up = true;

        Proxy() {
            try {
                server = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
            } catch (IOException ex) {
                throw new IllegalStateException(ex);
            }
            Thread.ofVirtual().start(this::accept);
        }

        String url() {
            return "jdbc:postgresql://127.0.0.1:" + server.getLocalPort() + target.getPath();
        }

        void cut() {
            up = false;
            sockets.forEach(Proxy::closeQuietly);
            sockets.clear();
        }

        void restore() {
            up = true;
        }

        private void accept() {
            while (!server.isClosed()) {
                try {
                    Socket client = server.accept();
                    if (!up) {
                        client.close();
                        continue;
                    }
                    Socket database = new Socket(target.getHost(), target.getPort());
                    sockets.add(client);
                    sockets.add(database);
                    Thread.ofVirtual().start(() -> copy(client, database));
                    Thread.ofVirtual().start(() -> copy(database, client));
                } catch (IOException ex) {
                    // closed by the test, or the database is not reachable: the client sees the same
                }
            }
        }

        private static void copy(Socket from, Socket to) {
            try (from; to) {
                from.getInputStream().transferTo(to.getOutputStream());
            } catch (IOException ex) {
                // cut by the test
            }
        }

        private static void closeQuietly(Socket socket) {
            try {
                socket.close();
            } catch (IOException ex) {
                // already closed
            }
        }

        @Override
        public void close() throws IOException {
            cut();
            server.close();
        }
    }
}
