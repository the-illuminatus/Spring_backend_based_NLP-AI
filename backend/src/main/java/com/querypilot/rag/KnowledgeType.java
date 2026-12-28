package com.querypilot.rag;

/** Kind of a {@link KnowledgeChunk}. Each kind is retrieved and rendered separately. */
public enum KnowledgeType {
    /** A business rule, status or metric definition: title and text. */
    RULE,
    /** A reviewed example: natural-language question and SQL. */
    SQL_EXAMPLE
}
