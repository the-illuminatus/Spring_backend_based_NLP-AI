package com.querypilot.rag;

import com.querypilot.config.RagProperties;
import com.querypilot.constant.ApplicationConstants;
import com.querypilot.exception.KnowledgeStoreUnavailableException;
import com.querypilot.exception.LLMException;
import com.zaxxer.hikari.HikariDataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.sql.Array;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * The Java side of the PostgreSQL index, with JDBC replaced by mocks that remember stored hashes. It says
 * nothing about the SQL itself: that needs a real database with pgvector.
 */
class PgKnowledgeIndexTest {

    private static final KnowledgeChunk RULE_A = rule("a", "Text a");
    private static final KnowledgeChunk RULE_B = rule("b", "Text b");

    private final GeminiEmbeddingClient client = mock(GeminiEmbeddingClient.class);
    private final HikariDataSource pool = mock(HikariDataSource.class);
    private final Set<String> storedHashes = ConcurrentHashMap.newKeySet();
    /** Per thread: while one request calls Gemini, another one may be reading from the database. */
    private final ThreadLocal<Integer> openConnections = ThreadLocal.withInitial(() -> 0);
    private final List<List<String>> embeddedIds = new ArrayList<>();

    @BeforeEach
    void setUp() throws SQLException {
        when(pool.getConnection()).thenAnswer(call -> connection());
        when(client.embedDocuments(anyList())).thenAnswer(call -> {
            assertThat(openConnections.get()).as("connections held during the Gemini call").isZero();
            List<KnowledgeChunk> chunks = call.getArgument(0);
            embeddedIds.add(chunks.stream().map(KnowledgeChunk::id).toList());
            return chunks.stream().map(chunk -> new float[PgKnowledgeIndex.DIMENSIONS]).toList();
        });
    }

    @Test
    void hashIsTheSha256OfTheExactEmbeddedText() {
        KnowledgeChunk chunk = new KnowledgeChunk("any-id", KnowledgeType.RULE, "Title \u00e9", "Text", null, null,
                List.of("t"), "s");
        // printf 'title: Title é | text: Text' | sha256sum   (UTF-8)
        assertThat(PgKnowledgeIndex.embedHash(chunk))
                .isEqualTo("cf1f8b02788ebf0870c64a0997d7bf57396d34adb577da8a43c00c5db56668cd");
    }

    @Test
    void onlyChangesToTheEmbeddedTextChangeTheHash() {
        String hash = PgKnowledgeIndex.embedHash(RULE_A);

        assertThat(PgKnowledgeIndex.embedHash(rule("a", "Text a, changed"))).isNotEqualTo(hash);
        assertThat(PgKnowledgeIndex.embedHash(rule("renamed", "Text a"))).isEqualTo(hash);
    }

    @Test
    void embedsAnEntryOnceEvenAfterARestart() {
        assertThat(index(RULE_A, RULE_B).prepare()).isTrue();
        assertThat(index(RULE_A, RULE_B).prepare()).isTrue();

        assertThat(embeddedIds).containsExactly(List.of("a", "b"));
        assertThat(storedHashes).containsExactlyInAnyOrder(
                PgKnowledgeIndex.embedHash(RULE_A), PgKnowledgeIndex.embedHash(RULE_B));
    }

    @Test
    void embedsOnlyTheChangedEntry() {
        index(RULE_A, RULE_B).prepare();
        index(RULE_A, rule("b", "Text b, changed")).prepare();

        assertThat(embeddedIds).containsExactly(List.of("a", "b"), List.of("b"));
    }

    @Test
    void noticesAVectorThatDisappearedWhileRunning() {
        PgKnowledgeIndex index = index(RULE_A, RULE_B);
        index.prepare();
        storedHashes.remove(PgKnowledgeIndex.embedHash(RULE_A));
        index.prepare();

        assertThat(embeddedIds).containsExactly(List.of("a", "b"), List.of("a"));
    }

    @Test
    void concurrentRequestsEmbedTheCorpusOnce() throws Exception {
        PgKnowledgeIndex index = index(RULE_A, RULE_B);
        CountDownLatch start = new CountDownLatch(1);
        try (ExecutorService threads = Executors.newFixedThreadPool(8)) {
            List<Future<Boolean>> results = new ArrayList<>();
            for (int i = 0; i < 8; i++) {
                results.add(threads.submit(() -> {
                    start.await();
                    return index.prepare();
                }));
            }
            start.countDown();
            for (Future<Boolean> result : results) {
                assertThat(result.get()).isTrue();
            }
        }
        assertThat(embeddedIds).hasSize(1);
    }

    @Test
    void emptyCorpusNeedsNeitherDatabaseNorGemini() {
        PgKnowledgeIndex index = index();

        assertThat(index.prepare()).isFalse();
        assertThat(index.nearest(new float[]{1}, KnowledgeType.RULE, 3)).isEmpty();
        verifyNoInteractions(pool, client);
    }

    @Test
    void geminiFailurePropagatesAndNothingIsStored() {
        when(client.embedDocuments(anyList())).thenThrow(new LLMException("gemini"));

        assertThatThrownBy(() -> index(RULE_A).prepare()).isInstanceOf(LLMException.class);
        assertThat(storedHashes).isEmpty();
    }

    @Test
    void databaseFailureIsReportedWithoutDetailsAndBeforeAnyGeminiCall() throws SQLException {
        for (String state : new String[]{"08001", "28P01", "3D000", "42501", "42P01", "42704", null}) {
            doThrow(new SQLException("jdbc:postgresql://secret-host/x", state)).when(pool).getConnection();

            assertThatThrownBy(() -> index(RULE_A).prepare()).as("SQLState %s", state)
                    .isInstanceOf(KnowledgeStoreUnavailableException.class)
                    .hasMessage(ApplicationConstants.KNOWLEDGE_STORE_UNAVAILABLE_MESSAGE);
        }
        verify(client, never()).embedDocuments(any());
    }

    @Test
    void databaseLostAfterPrepareFailsTheSearch() throws SQLException {
        PgKnowledgeIndex index = index(RULE_A);
        index.prepare();
        doThrow(new SQLException("gone", "08006")).when(pool).getConnection();

        assertThatThrownBy(() -> index.nearest(new float[]{1}, KnowledgeType.RULE, 3))
                .isInstanceOf(KnowledgeStoreUnavailableException.class);
    }

    @Test
    void searchMapsPositionsBackToEntriesOfTheRequestedType() throws SQLException {
        PgKnowledgeIndex index = index(example("x"), RULE_A, RULE_B);
        searchReturns(2, new double[]{2, 0.9}, new double[]{1, 0.8});

        assertThat(index.nearest(new float[]{1}, KnowledgeType.RULE, 3))
                .containsExactly(new RetrievedChunk(RULE_B, 0.9), new RetrievedChunk(RULE_A, 0.8));
    }

    @Test
    void searchFailsIfAVectorIsMissingInsteadOfLeavingTheEntryOut() throws SQLException {
        PgKnowledgeIndex index = index(RULE_A, RULE_B);
        searchReturns(1, new double[]{1, 0.8});

        assertThatThrownBy(() -> index.nearest(new float[]{1}, KnowledgeType.RULE, 3))
                .isInstanceOf(KnowledgeStoreUnavailableException.class);
    }

    @Test
    void vectorTextKeepsEveryFloatExactly() {
        float[] vector = {0.1f, -2.0E-4f, 1f / 3, Float.MIN_VALUE};
        String text = PgKnowledgeIndex.vectorText(vector);

        assertThat(text).startsWith("[0.1,-2.0E-4,").endsWith("]");
        String[] parts = text.substring(1, text.length() - 1).split(",");
        for (int i = 0; i < vector.length; i++) {
            assertThat(Float.parseFloat(parts[i])).isEqualTo(vector[i]);
        }
    }

    private PgKnowledgeIndex index(KnowledgeChunk... chunks) {
        return new PgKnowledgeIndex(new KnowledgeCorpus(List.of(chunks)), client, new RagProperties(), () -> pool);
    }

    private static KnowledgeChunk rule(String id, String text) {
        return new KnowledgeChunk(id, KnowledgeType.RULE, "title", text, null, null, List.of("t"), "test");
    }

    private static KnowledgeChunk example(String id) {
        return new KnowledgeChunk(id, KnowledgeType.SQL_EXAMPLE, "title", null, "q", "SELECT 1", List.of("t"), "test");
    }

    /** A connection that answers the "which are stored" query and the insert from {@link #storedHashes}. */
    private Connection connection() throws SQLException {
        openConnections.set(openConnections.get() + 1);
        Connection connection = mock(Connection.class);
        doAnswer(call -> {
            openConnections.set(openConnections.get() - 1);
            return null;
        }).when(connection).close();
        when(connection.createArrayOf(eq("text"), any())).thenAnswer(call -> {
            Object[] values = call.getArgument(1);
            Array array = mock(Array.class);
            when(array.getArray()).thenReturn(values);
            return array;
        });
        when(connection.prepareStatement(anyString())).thenAnswer(call -> {
            String sql = call.getArgument(0);
            PreparedStatement statement = mock(PreparedStatement.class);
            Object[] hashes = new Object[1];
            doAnswer(set -> hashes[0] = ((Array) set.getArgument(1)).getArray()).when(statement).setArray(eq(2), any());
            if (sql.equals(PgKnowledgeIndex.FIND_STORED)) {
                when(statement.executeQuery()).thenAnswer(query -> hashRows((Object[]) hashes[0]));
            } else if (sql.equals(PgKnowledgeIndex.INSERT)) {
                when(statement.executeUpdate()).thenAnswer(insert -> {
                    for (Object hash : (Object[]) hashes[0]) {
                        storedHashes.add((String) hash);
                    }
                    return 1;
                });
            }
            return statement;
        });
        return connection;
    }

    private ResultSet hashRows(Object[] requested) throws SQLException {
        List<String> found = new ArrayList<>();
        for (Object hash : requested) {
            if (storedHashes.contains((String) hash)) {
                found.add((String) hash);
            }
        }
        Iterator<String> rows = found.iterator();
        ResultSet result = mock(ResultSet.class);
        when(result.next()).thenAnswer(call -> rows.hasNext());
        when(result.getString(anyInt())).thenAnswer(call -> rows.next());
        return result;
    }

    /** @param rows pairs of position in the corpus (from 1) and score */
    private void searchReturns(int found, double[]... rows) throws SQLException {
        Connection connection = mock(Connection.class);
        PreparedStatement statement = mock(PreparedStatement.class);
        ResultSet result = mock(ResultSet.class);
        int[] current = {-1};
        when(result.next()).thenAnswer(call -> ++current[0] < rows.length);
        when(result.getInt("ord")).thenAnswer(call -> (int) rows[current[0]][0]);
        when(result.getDouble("score")).thenAnswer(call -> rows[current[0]][1]);
        when(result.getInt("found")).thenReturn(found);
        when(statement.executeQuery()).thenReturn(result);
        when(connection.prepareStatement(PgKnowledgeIndex.SEARCH)).thenReturn(statement);
        doReturn(connection).when(pool).getConnection();
    }
}
