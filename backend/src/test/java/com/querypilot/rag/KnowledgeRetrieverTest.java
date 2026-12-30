package com.querypilot.rag;

import com.querypilot.exception.LLMException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.List;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** Retrieval over real, recorded {@code gemini-embedding-2} vectors; no network. */
class KnowledgeRetrieverTest {

    private final KnowledgeCorpus corpus = new KnowledgeCorpus();
    private final RecordedEmbeddings embeddings = new RecordedEmbeddings();
    private final KnowledgeIndex index = new InMemoryKnowledgeIndex(corpus, embeddings);
    private final KnowledgeRetriever retriever = new KnowledgeRetriever(index, embeddings);

    static Stream<Arguments> questions() {
        return RetrievalQuestions.EXPECTED_RULE.entrySet().stream().map(e -> Arguments.of(e.getKey(), e.getValue()));
    }

    @ParameterizedTest(name = "{0} -> {1}")
    @MethodSource("questions")
    void findsTheRuleEachQuestionNeeds(String question, String expectedRule) {
        assertThat(ids(retriever.retrieve(question), KnowledgeType.RULE)).contains(expectedRule);
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("questions")
    void returnsThreeRulesBestFirstThenAtMostOneExample(String question, String ignored) {
        List<RetrievedChunk> retrieved = retriever.retrieve(question);

        assertThat(ids(retrieved, KnowledgeType.RULE)).hasSize(3);
        assertThat(ids(retrieved, KnowledgeType.SQL_EXAMPLE)).hasSizeLessThanOrEqualTo(1);
        assertThat(retrieved.subList(0, 3)).allMatch(r -> r.chunk().type() == KnowledgeType.RULE)
                .isSortedAccordingTo((a, b) -> Double.compare(b.score(), a.score()));
    }

    @Test
    void leavesOutAnExampleAboutOtherTables() {
        String question = "Number of requests that ended in an error last month";
        // The best-scoring chunk for this question is an example about users who never ran a query.
        float[] vector = embeddings.embedQuery(question);
        RetrievedChunk example = index.nearest(vector, KnowledgeType.SQL_EXAMPLE, 1).get(0);
        assertThat(example.chunk().id()).isEqualTo("example-users-without-queries");
        assertThat(example.score()).isGreaterThan(index.nearest(vector, KnowledgeType.RULE, 1).get(0).score());

        assertThat(ids(retriever.retrieve(question), KnowledgeType.SQL_EXAMPLE)).isEmpty();
    }

    @Test
    void includesAnExampleThatFitsTheRules() {
        assertThat(ids(retriever.retrieve("How many bookmarked questions does each person keep?"),
                KnowledgeType.SQL_EXAMPLE)).containsExactly("example-saved-queries-ranking");
    }

    @Test
    void embedsTheCorpusOnceAndEachQuestionOnce() {
        retriever.retrieve(RetrievalQuestions.FAILED_QUERIES);
        retriever.retrieve(RetrievalQuestions.FAILED_QUERIES);

        assertThat(embeddings.calls).isEqualTo(1 + 2);
    }

    @Test
    void failedCorpusEmbeddingPropagatesAndIsRetriedByTheNextQuestion() {
        GeminiEmbeddingClient client = mock(GeminiEmbeddingClient.class);
        when(client.embedDocuments(anyList())).thenThrow(new LLMException("down"))
                .thenReturn(embeddings.embedDocuments(corpus.chunks()));
        when(client.embedQuery(any())).thenReturn(embeddings.embedQuery(RetrievalQuestions.FAILED_QUERIES));
        KnowledgeRetriever flaky = new KnowledgeRetriever(new InMemoryKnowledgeIndex(corpus, client), client);

        assertThatThrownBy(() -> flaky.retrieve("q")).isInstanceOf(LLMException.class).hasMessage("down");
        verify(client, never()).embedQuery(any()); // the corpus comes first: no wasted call for the question
        assertThat(flaky.retrieve("q")).isNotEmpty();
        verify(client, times(2)).embedDocuments(anyList());
    }

    @Test
    void emptyCorpusGivesNoKnowledgeAndNoCalls() {
        GeminiEmbeddingClient client = mock(GeminiEmbeddingClient.class);

        KnowledgeIndex empty = new InMemoryKnowledgeIndex(new KnowledgeCorpus(List.of()), client);

        assertThat(new KnowledgeRetriever(empty, client).retrieve("q")).isEmpty();
        verifyNoInteractions(client);
    }

    private static List<String> ids(List<RetrievedChunk> retrieved, KnowledgeType type) {
        return retrieved.stream().map(RetrievedChunk::chunk).filter(c -> c.type() == type).map(KnowledgeChunk::id).toList();
    }
}
