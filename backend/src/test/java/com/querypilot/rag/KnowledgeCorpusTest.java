package com.querypilot.rag;

import com.querypilot.validator.DefaultSQLValidator;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Locale;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class KnowledgeCorpusTest {

    private final List<KnowledgeChunk> chunks = new KnowledgeCorpus().chunks();

    private List<KnowledgeChunk> ofType(KnowledgeType type) {
        return chunks.stream().filter(chunk -> chunk.type() == type).toList();
    }

    @Test
    void hasTenRulesAndFiveExamplesOnKnownTables() {
        assertThat(ofType(KnowledgeType.RULE)).hasSize(10);
        assertThat(ofType(KnowledgeType.SQL_EXAMPLE)).hasSize(5);
        assertThat(chunks).allSatisfy(chunk -> assertThat(
                Set.of("users", "query_history", "query_job", "saved_queries")).containsAll(chunk.tables()));
    }

    @Test
    void everySqlExamplePassesTheExistingValidator() {
        DefaultSQLValidator validator = new DefaultSQLValidator();
        assertThat(ofType(KnowledgeType.SQL_EXAMPLE)).allSatisfy(chunk -> validator.validate(chunk.sql()));
    }

    @Test
    void examplesAreEmbeddedByQuestionAndRulesByText() {
        KnowledgeChunk example = ofType(KnowledgeType.SQL_EXAMPLE).get(0);
        assertThat(GeminiEmbeddingClient.documentText(example))
                .isEqualTo("title: " + example.title() + " | text: " + example.question())
                .doesNotContain("SELECT");
        KnowledgeChunk rule = ofType(KnowledgeType.RULE).get(0);
        assertThat(GeminiEmbeddingClient.documentText(rule))
                .isEqualTo("title: " + rule.title() + " | text: " + rule.text());
    }

    @Test
    void containsNoPasswordsEmailAddressesOrTestQuestions() {
        assertThat(chunks).allSatisfy(chunk -> {
            String all = chunk.toString().toLowerCase(Locale.ROOT);
            assertThat(all).doesNotContain("password").doesNotContain("@");
            RetrievalQuestions.EXPECTED_RULE.keySet().forEach(
                    question -> assertThat(all).doesNotContain(question.toLowerCase(Locale.ROOT)));
        });
    }

    @Test
    void rejectsDuplicateIdsAndIncompleteEntries() {
        KnowledgeChunk chunk = chunks.get(0);
        assertThatThrownBy(() -> new KnowledgeCorpus(List.of(chunk, chunk))).hasMessageContaining(chunk.id());
        assertThatThrownBy(() -> new KnowledgeChunk("x", KnowledgeType.SQL_EXAMPLE, "t", null, "q", null,
                List.of("users"), "s")).hasMessage("Knowledge entry 'x' has no sql");
    }
}
