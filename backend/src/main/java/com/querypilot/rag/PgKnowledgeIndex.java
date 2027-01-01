package com.querypilot.rag;

import com.querypilot.config.RagProperties;
import com.querypilot.exception.KnowledgeStoreUnavailableException;
import com.zaxxer.hikari.HikariDataSource;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Array;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;

/**
 * The packaged {@link KnowledgeCorpus} searched by exact cosine similarity in PostgreSQL with pgvector.
 * The database keeps only vectors, so they survive a restart; the content always comes from the corpus.
 * <p>
 * A vector is stored under the SHA-256 of the exact text that was embedded, and every search names the
 * hashes of the current corpus. A changed entry therefore gets a new vector, and rows of old entries are
 * never found. Any database problem is a {@link KnowledgeStoreUnavailableException}; there is no fallback
 * to {@link InMemoryKnowledgeIndex}.
 */
@Component
@ConditionalOnProperty(prefix = "querypilot.rag", name = "enabled", havingValue = "true")
@ConditionalOnProperty(prefix = "querypilot.rag", name = "store", havingValue = "postgres")
public class PgKnowledgeIndex implements KnowledgeIndex {

    private static final Logger log = LoggerFactory.getLogger(PgKnowledgeIndex.class);

    /** Fixed by the column type {@code vector(768)}. */
    static final int DIMENSIONS = 768;

    static final String FIND_STORED = """
            SELECT embed_hash FROM knowledge_embedding WHERE profile = ? AND embed_hash = ANY (?)
            """;

    /** One statement, so all rows are saved or none; no transaction is needed. */
    static final String INSERT = """
            INSERT INTO knowledge_embedding (profile, embed_hash, embedding)
            SELECT ?, n.embed_hash, CAST(n.embedding AS vector)
            FROM unnest(?, ?) AS n (embed_hash, embedding)
            ON CONFLICT (profile, embed_hash) DO NOTHING
            """;

    /** {@code ord} is the position in the given hashes (from 1); {@code found} counts matches before LIMIT. */
    static final String SEARCH = """
            SELECT c.ord, 1 - (e.embedding <=> q.embedding) AS score, count(*) OVER () AS found
            FROM unnest(?) WITH ORDINALITY AS c (embed_hash, ord)
            JOIN knowledge_embedding e ON e.profile = ? AND e.embed_hash = c.embed_hash
            CROSS JOIN (SELECT CAST(? AS vector) AS embedding) q
            ORDER BY e.embedding <=> q.embedding, c.ord
            LIMIT ?
            """;

    private final KnowledgeCorpus corpus;
    private final GeminiEmbeddingClient embeddingClient;
    private final String profile;
    private final HikariDataSource pool;

    /** In corpus order. The corpus cannot change while the application runs, so neither can the hashes. */
    private final Map<String, KnowledgeChunk> chunksByHash = new LinkedHashMap<>();

    private final Object embeddingLock = new Object();

    @Autowired
    public PgKnowledgeIndex(KnowledgeCorpus corpus, GeminiEmbeddingClient embeddingClient, RagProperties properties,
                            @Value("${spring.datasource.url:}") String operationalUrl,
                            @Value("${spring.datasource.username:}") String operationalUsername) {
        this(corpus, embeddingClient, properties, () -> PgConnectionPool.open(
                properties.getPostgres(), operationalUrl, operationalUsername));
    }

    PgKnowledgeIndex(KnowledgeCorpus corpus, GeminiEmbeddingClient embeddingClient, RagProperties properties,
                     Supplier<HikariDataSource> pool) {
        if (properties.getEmbeddingDimensions() != DIMENSIONS) {
            throw new IllegalStateException("querypilot.rag.embedding-dimensions must be " + DIMENSIONS
                    + " when querypilot.rag.store=postgres");
        }
        this.corpus = corpus;
        this.embeddingClient = embeddingClient;
        this.profile = properties.getEmbeddingModel() + ":" + properties.getEmbeddingDimensions();
        corpus.chunks().forEach(chunk -> chunksByHash.putIfAbsent(embedHash(chunk), chunk));
        this.pool = pool.get();
    }

    @PreDestroy
    void close() {
        pool.close();
    }

    /**
     * Embeds and stores the corpus entries that have no vector yet. Checked every time, because a missing
     * vector would otherwise silently remove an entry from the search.
     */
    @Override
    public boolean prepare() {
        if (chunksByHash.isEmpty()) {
            return false;
        }
        if (!missing().isEmpty()) {
            synchronized (embeddingLock) {
                Map<String, KnowledgeChunk> missing = missing(); // another request may have stored them
                if (!missing.isEmpty()) {
                    // No connection is held during this call.
                    List<float[]> vectors = embeddingClient.embedDocuments(List.copyOf(missing.values()));
                    store(missing.keySet(), vectors);
                    log.info("Embedded {} of {} knowledge entries", missing.size(), chunksByHash.size());
                }
            }
        }
        return true;
    }

    /** Entries with equal scores keep their corpus order. */
    @Override
    public List<RetrievedChunk> nearest(float[] questionVector, KnowledgeType type, int limit) {
        List<KnowledgeChunk> candidates = corpus.chunks().stream().filter(chunk -> chunk.type() == type).toList();
        if (candidates.isEmpty()) {
            return List.of();
        }
        return withConnection(connection -> {
            try (PreparedStatement statement = connection.prepareStatement(SEARCH)) {
                statement.setArray(1, textArray(connection,
                        candidates.stream().map(PgKnowledgeIndex::embedHash).toList()));
                statement.setString(2, profile);
                statement.setString(3, vectorText(questionVector));
                statement.setInt(4, limit);
                List<RetrievedChunk> nearest = new ArrayList<>();
                int found = 0;
                try (ResultSet rows = statement.executeQuery()) {
                    while (rows.next()) {
                        found = rows.getInt("found");
                        nearest.add(new RetrievedChunk(candidates.get(rows.getInt("ord") - 1), rows.getDouble("score")));
                    }
                }
                if (found != candidates.size()) {
                    throw new SQLException("Only " + found + " of " + candidates.size() + " vectors are stored");
                }
                return nearest;
            }
        });
    }

    private Map<String, KnowledgeChunk> missing() {
        Set<String> stored = withConnection(connection -> {
            try (PreparedStatement statement = connection.prepareStatement(FIND_STORED)) {
                statement.setString(1, profile);
                statement.setArray(2, textArray(connection, chunksByHash.keySet()));
                Set<String> hashes = new HashSet<>();
                try (ResultSet rows = statement.executeQuery()) {
                    while (rows.next()) {
                        hashes.add(rows.getString(1));
                    }
                }
                return hashes;
            }
        });
        Map<String, KnowledgeChunk> missing = new LinkedHashMap<>(chunksByHash);
        missing.keySet().removeAll(stored);
        return missing;
    }

    private void store(Collection<String> hashes, List<float[]> vectors) {
        withConnection(connection -> {
            try (PreparedStatement statement = connection.prepareStatement(INSERT)) {
                statement.setString(1, profile);
                statement.setArray(2, textArray(connection, hashes));
                statement.setArray(3, textArray(connection,
                        vectors.stream().map(PgKnowledgeIndex::vectorText).toList()));
                return statement.executeUpdate();
            }
        });
    }

    /** SHA-256 of the exact text sent to Gemini, as 64 lowercase hexadecimal characters. */
    static String embedHash(KnowledgeChunk chunk) {
        try {
            byte[] text = GeminiEmbeddingClient.documentText(chunk).getBytes(StandardCharsets.UTF_8);
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(text));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException(ex); // every Java platform has SHA-256
        }
    }

    /** pgvector's text form, such as {@code [0.1,-2.0E-4]}. */
    static String vectorText(float[] vector) {
        StringBuilder text = new StringBuilder("[");
        for (int i = 0; i < vector.length; i++) {
            text.append(i == 0 ? "" : ",").append(vector[i]);
        }
        return text.append("]").toString();
    }

    private static Array textArray(Connection connection, Collection<String> values) throws SQLException {
        return connection.createArrayOf("text", values.toArray());
    }

    private interface Work<T> {
        T on(Connection connection) throws SQLException;
    }

    private <T> T withConnection(Work<T> work) {
        try (Connection connection = pool.getConnection()) {
            return work.on(connection);
        } catch (SQLException ex) {
            throw unavailable(ex);
        }
    }

    /** Logs what to check, but not the exception: its text can contain the address and the user name. */
    private static KnowledgeStoreUnavailableException unavailable(SQLException cause) {
        String sqlState = cause.getSQLState();
        log.error("Knowledge store unavailable: {} (SQLState {})", reason(sqlState), sqlState);
        return new KnowledgeStoreUnavailableException(cause);
    }

    private static String reason(String sqlState) {
        if (sqlState == null) {
            return "no usable connection, or incomplete data";
        }
        return switch (sqlState) {
            case "42P01" -> "table knowledge_embedding does not exist; run V1__knowledge_embedding.sql";
            case "42704", "42883" -> "the pgvector extension is missing";
            case "42501" -> "the user lacks a permission";
            case "3D000" -> "the database does not exist";
            case "28P01", "28000" -> "the login was refused";
            default -> sqlState.startsWith("08") ? "the database cannot be reached" : "unexpected database error";
        };
    }
}
