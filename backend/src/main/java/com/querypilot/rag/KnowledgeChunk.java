package com.querypilot.rag;

import java.util.List;

/**
 * One reviewed entry of the knowledge corpus ({@code rag/knowledge.yml}).
 *
 * @param text     the rule; {@code null} for a {@link KnowledgeType#SQL_EXAMPLE}
 * @param question the example's question; {@code null} for a {@link KnowledgeType#RULE}
 * @param sql      the example's SQL; {@code null} for a {@link KnowledgeType#RULE}
 * @param source   where the fact comes from, for review
 */
public record KnowledgeChunk(String id, KnowledgeType type, String title, String text,
                             String question, String sql, List<String> tables, String source) {

    public KnowledgeChunk {
        require(id, "id", id);
        if (type == null) {
            throw new IllegalArgumentException("Knowledge entry '" + id + "' has no type");
        }
        require(title, "title", id);
        require(source, "source", id);
        if (tables == null || tables.isEmpty()) {
            throw new IllegalArgumentException("Knowledge entry '" + id + "' has no tables");
        }
        tables = List.copyOf(tables);
        if (type == KnowledgeType.RULE) {
            require(text, "text", id);
        } else {
            require(question, "question", id);
            require(sql, "sql", id);
        }
    }

    /** What is embedded: the rule text, or an example's question (users type questions, not SQL). */
    public String embeddingText() {
        return type == KnowledgeType.RULE ? text : question;
    }

    private static void require(String value, String field, String id) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException("Knowledge entry '" + id + "' has no " + field);
        }
    }
}
