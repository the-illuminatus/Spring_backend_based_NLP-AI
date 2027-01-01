package com.querypilot.rag;

import com.querypilot.config.GeminiConfig;
import com.querypilot.config.RagProperties;
import com.querypilot.exception.KnowledgeStoreUnavailableException;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.restclient.RestTemplateBuilder;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.IntFunction;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.within;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

/** {@link PgKnowledgeIndex} on a real pgvector database, with recorded vectors; no Gemini call. */
@EnabledIfEnvironmentVariable(named = PgVectorTestDatabase.URL, matches = ".+")
class PgKnowledgeIndexPostgresTest {

    /** pgvector calculates the dot product in float, {@link InMemoryKnowledgeIndex} in double. */
    private static final double SCORE_TOLERANCE = 0.000005;

    private static final RecordedEmbeddings RECORDED = new RecordedEmbeddings();

    private final KnowledgeCorpus corpus = new KnowledgeCorpus();
    private final String model = PgVectorTestDatabase.newModel();
    private final List<PgKnowledgeIndex> opened = new ArrayList<>();

    @AfterEach
    void closePools() {
        opened.forEach(PgKnowledgeIndex::close);
    }

    @AfterAll
    static void deleteOwnRows() throws SQLException {
        PgVectorTestDatabase.deleteRowsOfThisRun();
    }

    // ---- persistence

    @Test
    void storesTheCorpusOnceAndASecondInstanceReusesIt() throws SQLException {
        CountingClient first = new CountingClient();
        CountingClient second = new CountingClient();

        assertThat(index(model, corpus, first).prepare()).isTrue();
        assertThat(first.embedded).hasSize(15);
        assertThat(PgVectorTestDatabase.rows(model)).isEqualTo(15);

        PgKnowledgeIndex restarted = index(model, corpus, second);
        assertThat(restarted.prepare()).isTrue();
        assertThat(restarted.nearest(vector(0), KnowledgeType.RULE, 3)).hasSize(3);
        assertThat(second.embedded).isEmpty();
        assertThat(PgVectorTestDatabase.rows(model)).isEqualTo(15);
    }

    @Test
    void aChangedEntryIsEmbeddedAloneAndItsOldVectorIsNeverFound() throws SQLException {
        KnowledgeChunk old = rule("changing", "old text");
        KnowledgeChunk changed = rule("changing", "new text");
        CountingClient client = new CountingClient(chunk -> chunk.equals(old) ? vector(0) : vector(1));
        index(model, with(old), client).prepare();
        client.embedded.clear();

        PgKnowledgeIndex index = index(model, with(changed), client);
        index.prepare();

        assertThat(client.embedded).containsExactly(changed);
        assertThat(PgVectorTestDatabase.rows(model)).isEqualTo(17); // 15 + old + new
        // The question equals the old vector, so the old row would be the best match.
        List<RetrievedChunk> all = index.nearest(vector(0), KnowledgeType.RULE, 100);
        assertThat(all).hasSize(11).extracting(RetrievedChunk::chunk).contains(changed).doesNotContain(old);
        assertThat(all).allSatisfy(result -> assertThat(result.score()).isLessThan(0.99));
    }

    // ---- concurrency

    @Test
    void concurrentRequestsInOneInstanceEmbedOnce() throws Exception {
        CountingClient client = new CountingClient();
        PgKnowledgeIndex index = index(model, corpus, client);

        inParallel(8, number -> index::prepare);

        assertThat(client.calls).hasValue(1);
        assertThat(PgVectorTestDatabase.rows(model)).isEqualTo(15);
    }

    @Test
    void instancesThatEmbedAtTheSameTimeStoreEachVectorOnce() throws Exception {
        // Every instance has found nothing stored before any of them inserts, so the inserts do collide.
        CyclicBarrier allEmbedding = new CyclicBarrier(4);
        List<CountingClient> clients = new ArrayList<>();
        List<PgKnowledgeIndex> instances = new ArrayList<>();
        for (int i = 0; i < 4; i++) {
            CountingClient client = new CountingClient();
            client.waitBeforeAnswer = allEmbedding;
            clients.add(client);
            instances.add(index(model, corpus, client));
        }

        inParallel(4, number -> instances.get(number)::prepare);

        assertThat(clients).allSatisfy(client -> assertThat(client.calls).hasValue(1));
        assertThat(PgVectorTestDatabase.rows(model)).isEqualTo(15);
    }

    @Test
    void theTableRejectsDuplicatesAndInvalidRows() throws SQLException {
        String hash = "a".repeat(64);
        String valid = PgKnowledgeIndex.vectorText(vector(0));
        insert(model, hash, valid);

        assertSqlState("23505", () -> insert(model, hash, valid));
        assertSqlState("23514", () -> insert(model, "A".repeat(64), valid));
        assertSqlState("23514", () -> insert(model, "a".repeat(63), valid));
        assertSqlState("23514", () -> insert(" ", hash, valid));
        assertSqlState("22000", () -> insert(model, "b".repeat(64), "[1,2,3]"));
    }

    // ---- retrieval

    static Stream<String> questions() {
        return Stream.concat(RetrievalQuestions.EXPECTED_RULE.keySet().stream(), RetrievalQuestions.CONTROLS.stream());
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("questions")
    void findsTheSameAsTheInMemoryIndex(String question) {
        KnowledgeIndex postgres = index(model, corpus, RECORDED);
        KnowledgeIndex inMemory = new InMemoryKnowledgeIndex(corpus, RECORDED);
        postgres.prepare();

        // What a preview uses ...
        assertSame(new KnowledgeRetriever(postgres, RECORDED).retrieve(question),
                new KnowledgeRetriever(inMemory, RECORDED).retrieve(question));
        // ... and the complete ranking.
        float[] vector = RECORDED.embedQuery(question);
        for (KnowledgeType type : KnowledgeType.values()) {
            assertSame(postgres.nearest(vector, type, 100), inMemory.nearest(vector, type, 100));
        }
    }

    private static void assertSame(List<RetrievedChunk> actual, List<RetrievedChunk> expected) {
        assertThat(actual).isNotEmpty().extracting(RetrievedChunk::chunk)
                .containsExactlyElementsOf(expected.stream().map(RetrievedChunk::chunk).toList());
        for (int i = 0; i < expected.size(); i++) {
            assertThat(actual.get(i).score()).isCloseTo(expected.get(i).score(), within(SCORE_TOLERANCE));
        }
    }

    @Test
    void equalScoresKeepCorpusOrder() {
        List<KnowledgeChunk> chunks = new ArrayList<>();
        for (int i = 0; i < 20; i++) {
            chunks.add(rule("r" + i, "text " + i));
        }
        PgKnowledgeIndex index = index(model, new KnowledgeCorpus(chunks), new CountingClient(chunk -> vector(0)));
        index.prepare();

        assertThat(index.nearest(vector(1), KnowledgeType.RULE, 20)).extracting(RetrievedChunk::chunk)
                .containsExactlyElementsOf(chunks);
        assertThat(index.nearest(vector(1), KnowledgeType.RULE, 3)).extracting(RetrievedChunk::chunk)
                .containsExactlyElementsOf(chunks.subList(0, 3));
    }

    @Test
    void vectorsOfAnotherModelAreNeitherReusedNorSearched() throws SQLException {
        KnowledgeCorpus one = new KnowledgeCorpus(List.of(rule("r", "text")));
        String otherModel = PgVectorTestDatabase.newModel();
        CountingClient client = new CountingClient(chunk -> vector(0));
        CountingClient otherClient = new CountingClient(chunk -> vector(1));
        PgKnowledgeIndex index = index(model, one, client);
        PgKnowledgeIndex other = index(otherModel, one, otherClient);
        index.prepare();
        other.prepare();

        assertThat(otherClient.embedded).hasSize(1);
        assertThat(index.nearest(vector(0), KnowledgeType.RULE, 9)).singleElement()
                .satisfies(result -> assertThat(result.score()).isCloseTo(1, within(SCORE_TOLERANCE)));
        assertThat(other.nearest(vector(0), KnowledgeType.RULE, 9)).singleElement()
                .satisfies(result -> assertThat(result.score()).isLessThan(0.99));
    }

    @Test
    void aVectorDeletedWhileRunningFailsTheSearchAndIsReplacedByPrepare() throws SQLException {
        CountingClient client = new CountingClient();
        PgKnowledgeIndex index = index(model, corpus, client);
        index.prepare();
        client.embedded.clear();
        KnowledgeChunk deleted = corpus.chunks().get(0);
        try (Connection owner = PgVectorTestDatabase.asOwner(); PreparedStatement delete = owner.prepareStatement(
                "DELETE FROM knowledge_embedding WHERE profile = ? AND embed_hash = ?")) {
            delete.setString(1, model + ":768");
            delete.setString(2, PgKnowledgeIndex.embedHash(deleted));
            assertThat(delete.executeUpdate()).isEqualTo(1);
        }

        assertThatThrownBy(() -> index.nearest(vector(0), deleted.type(), 3))
                .isInstanceOf(KnowledgeStoreUnavailableException.class);
        index.prepare();
        assertThat(client.embedded).containsExactly(deleted);
        assertThat(index.nearest(vector(0), deleted.type(), 3)).hasSize(3);
    }

    // ---- permissions

    @Test
    void theApplicationMayReadAndInsert() throws SQLException {
        insert(model, "c".repeat(64), PgKnowledgeIndex.vectorText(vector(0)));
        try (Connection app = PgVectorTestDatabase.asApp(); var statement = app.createStatement();
             var rows = statement.executeQuery("SELECT count(*) FROM knowledge_embedding")) {
            assertThat(rows.next()).isTrue();
            assertThat(rows.getInt(1)).isPositive();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "UPDATE knowledge_embedding SET created_at = now()",
            "DELETE FROM knowledge_embedding",
            "TRUNCATE knowledge_embedding",
            "CREATE TABLE not_allowed (id int)",
            "CREATE TEMP TABLE not_allowed (id int)",
            "CREATE SCHEMA not_allowed",
            "CREATE INDEX not_allowed ON knowledge_embedding (created_at)",
            "ALTER TABLE knowledge_embedding ADD COLUMN not_allowed int",
            "DROP TABLE knowledge_embedding",
            "ALTER SCHEMA public RENAME TO not_allowed",
            "ALTER EXTENSION vector UPDATE",
            "DROP EXTENSION vector CASCADE"})
    void theApplicationMayDoNothingElse(String sql) throws SQLException {
        try (Connection app = PgVectorTestDatabase.asApp(); var statement = app.createStatement()) {
            app.setAutoCommit(false); // never committed, in case it is allowed after all
            try {
                assertSqlState("42501", () -> statement.execute(sql)); // insufficient_privilege
            } finally {
                app.rollback();
            }
        }
    }

    // ---- failures

    @Test
    void wrongPasswordDatabaseOrTableIsReportedBeforeAnyGeminiCall() {
        String server = PgVectorTestDatabase.url().replaceFirst("/[^/]*$", "/");
        List<Consumer<RagProperties.Postgres>> mistakes = List.of(
                settings -> settings.setPassword("wrong"),
                settings -> settings.setUrl(server + "does_not_exist"),
                settings -> settings.setUrl(server + "postgres")); // exists, without the table
        for (Consumer<RagProperties.Postgres> mistake : mistakes) {
            RagProperties properties = PgVectorTestDatabase.properties(model);
            mistake.accept(properties.getPostgres());
            GeminiEmbeddingClient client = mock(GeminiEmbeddingClient.class);

            assertThatThrownBy(() -> new KnowledgeRetriever(index(properties, corpus, client), client).retrieve("q"))
                    .isInstanceOf(KnowledgeStoreUnavailableException.class);
            verifyNoInteractions(client);
        }
    }

    @Test
    void databaseLostAfterPrepareFailsTheSearch() throws Exception {
        try (PgVectorTestDatabase.Proxy proxy = new PgVectorTestDatabase.Proxy()) {
            RagProperties properties = PgVectorTestDatabase.properties(model);
            properties.getPostgres().setUrl(proxy.url());
            PgKnowledgeIndex index = index(properties, corpus, RECORDED);
            index.prepare();
            proxy.cut();

            assertThatThrownBy(() -> index.nearest(vector(0), KnowledgeType.RULE, 3))
                    .isInstanceOf(KnowledgeStoreUnavailableException.class);
        }
    }

    // ---- helpers

    private PgKnowledgeIndex index(String model, KnowledgeCorpus corpus, GeminiEmbeddingClient client) {
        return index(PgVectorTestDatabase.properties(model), corpus, client);
    }

    private PgKnowledgeIndex index(RagProperties properties, KnowledgeCorpus corpus, GeminiEmbeddingClient client) {
        PgKnowledgeIndex index = new PgKnowledgeIndex(corpus, client, properties, "", "");
        opened.add(index);
        return index;
    }

    private KnowledgeCorpus with(KnowledgeChunk extra) {
        return new KnowledgeCorpus(Stream.concat(corpus.chunks().stream(), Stream.of(extra)).toList());
    }

    private static KnowledgeChunk rule(String id, String text) {
        return new KnowledgeChunk(id, KnowledgeType.RULE, "title", text, null, null, List.of("t"), "test");
    }

    /** One of two real vectors that are not similar. */
    private static float[] vector(int number) {
        return RECORDED.embedQuery(RetrievalQuestions.CONTROLS.get(number));
    }

    private static void insert(String model, String hash, String vector) throws SQLException {
        try (Connection app = PgVectorTestDatabase.asApp(); PreparedStatement insert = app.prepareStatement(
                "INSERT INTO knowledge_embedding (profile, embed_hash, embedding) VALUES (?, ?, CAST(? AS vector))")) {
            insert.setString(1, model.isBlank() ? model : model + ":768");
            insert.setString(2, hash);
            insert.setString(3, vector);
            insert.executeUpdate();
        }
    }

    private static void assertSqlState(String expected, ThrowingCallable call) {
        assertThatThrownBy(call).isInstanceOfSatisfying(SQLException.class,
                ex -> assertThat(ex.getSQLState()).as(ex.getMessage()).isEqualTo(expected));
    }

    private static void inParallel(int threads, IntFunction<Callable<Boolean>> task) throws Exception {
        CyclicBarrier start = new CyclicBarrier(threads);
        try (ExecutorService pool = Executors.newFixedThreadPool(threads)) {
            List<Future<Boolean>> results = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                Callable<Boolean> call = task.apply(i);
                results.add(pool.submit(() -> {
                    start.await(30, TimeUnit.SECONDS);
                    return call.call();
                }));
            }
            for (Future<Boolean> result : results) {
                assertThat(result.get()).isTrue();
            }
        }
    }

    /** Answers with recorded vectors, or with the given ones, and remembers what was embedded. */
    private static final class CountingClient extends GeminiEmbeddingClient {

        private final Function<KnowledgeChunk, float[]> vectors;
        private final List<KnowledgeChunk> embedded = new CopyOnWriteArrayList<>();
        private final AtomicInteger calls = new AtomicInteger();
        private CyclicBarrier waitBeforeAnswer;

        CountingClient() {
            this(chunk -> RECORDED.embedDocuments(List.of(chunk)).get(0));
        }

        CountingClient(Function<KnowledgeChunk, float[]> vectors) {
            super(config(), new RagProperties(), new RestTemplateBuilder());
            this.vectors = vectors;
        }

        private static GeminiConfig config() {
            GeminiConfig config = new GeminiConfig();
            config.setTimeout(1000); // the HTTP client is built but never used
            return config;
        }

        @Override
        public List<float[]> embedDocuments(List<KnowledgeChunk> chunks) {
            calls.incrementAndGet();
            embedded.addAll(chunks);
            if (waitBeforeAnswer != null) {
                try {
                    waitBeforeAnswer.await(30, TimeUnit.SECONDS);
                } catch (Exception ex) {
                    throw new IllegalStateException(ex);
                }
            }
            return chunks.stream().map(vectors).toList();
        }

        @Override
        List<float[]> embed(List<String> texts) {
            throw new AssertionError("no Gemini call in this test");
        }
    }
}
