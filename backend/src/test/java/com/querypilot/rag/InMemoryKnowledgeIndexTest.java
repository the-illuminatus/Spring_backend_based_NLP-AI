package com.querypilot.rag;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** Search only; selection is covered by {@link KnowledgeRetrieverTest}. */
class InMemoryKnowledgeIndexTest {

    private final GeminiEmbeddingClient client = mock(GeminiEmbeddingClient.class);

    @Test
    void returnsOnlyTheRequestedTypeBestFirstUpToTheLimit() {
        KnowledgeIndex index = index(List.of(rule("far"), example("ex"), rule("near"), rule("middle")),
                new float[]{0, 1}, new float[]{1, 0}, new float[]{1, 0}, new float[]{1, 1});
        float[] question = {1, 0};

        assertThat(ids(index.nearest(question, KnowledgeType.RULE, 2))).containsExactly("near", "middle");
        assertThat(ids(index.nearest(question, KnowledgeType.RULE, 9))).containsExactly("near", "middle", "far");
        assertThat(ids(index.nearest(question, KnowledgeType.SQL_EXAMPLE, 9))).containsExactly("ex");
        assertThat(index.nearest(question, KnowledgeType.RULE, 1).get(0).score()).isCloseTo(1, within(1e-9));
    }

    @Test
    void equalScoresKeepCorpusOrder() {
        KnowledgeIndex index = index(List.of(rule("b"), rule("a"), rule("c")),
                new float[]{1, 0}, new float[]{1, 0}, new float[]{1, 0});

        assertThat(ids(index.nearest(new float[]{1, 0}, KnowledgeType.RULE, 3))).containsExactly("b", "a", "c");
    }

    @Test
    void emptyCorpusHasNothingToSearchAndIsNeverEmbedded() {
        KnowledgeIndex index = new InMemoryKnowledgeIndex(new KnowledgeCorpus(List.of()), client);

        assertThat(index.prepare()).isFalse();
        assertThat(index.nearest(new float[]{1, 0}, KnowledgeType.RULE, 3)).isEmpty();
        verifyNoInteractions(client);
    }

    @Test
    void cosineIgnoresLength() {
        assertThat(InMemoryKnowledgeIndex.cosine(new float[]{1, 0}, new float[]{5, 0})).isCloseTo(1, within(1e-9));
        assertThat(InMemoryKnowledgeIndex.cosine(new float[]{1, 0}, new float[]{0, 2})).isCloseTo(0, within(1e-9));
        assertThat(InMemoryKnowledgeIndex.cosine(new float[]{1, 1}, new float[]{-1, -1})).isCloseTo(-1, within(1e-9));
    }

    private KnowledgeIndex index(List<KnowledgeChunk> chunks, float[]... vectors) {
        when(client.embedDocuments(anyList())).thenReturn(List.of(vectors));
        return new InMemoryKnowledgeIndex(new KnowledgeCorpus(chunks), client);
    }

    private static KnowledgeChunk rule(String id) {
        return new KnowledgeChunk(id, KnowledgeType.RULE, "title", "text", null, null, List.of("t"), "test");
    }

    private static KnowledgeChunk example(String id) {
        return new KnowledgeChunk(id, KnowledgeType.SQL_EXAMPLE, "title", null, "q", "SELECT 1", List.of("t"), "test");
    }

    private static List<String> ids(List<RetrievedChunk> retrieved) {
        return retrieved.stream().map(r -> r.chunk().id()).toList();
    }
}
