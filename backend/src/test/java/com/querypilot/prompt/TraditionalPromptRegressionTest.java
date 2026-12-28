package com.querypilot.prompt;

import com.querypilot.dto.request.PromptRequest;
import com.querypilot.dto.response.MetadataResponse;
import com.querypilot.service.impl.PromptServiceImpl;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The traditional prompt must stay byte-for-byte what it was before RAG-1. {@link #BASELINE} was
 * captured from the unmodified code of commit {@code 2390c0a}; do not update it to make a change pass.
 * It is a text block because text blocks always use LF: a resource file would get CRLF line endings
 * from a Windows checkout ({@code core.autocrlf}).
 */
class TraditionalPromptRegressionTest {

    private static final String QUESTION = "How many queries has each user run?";
    private static final String BASELINE_SHA256 = "f34b3a91f9ca6654fd0b73cdd58d3cfa8c87d1d6820ba848dc737d5e7d7d888a";

    private static final String BASELINE = """
            ----------------------------------------
            SYSTEM
            ----------------------------------------
            You are an expert PostgreSQL database assistant embedded in QueryPilot, a natural-language-to-SQL system. Your task is to translate the question in USER QUESTION into a single PostgreSQL SQL query, using only the schema described in DATABASE METADATA and following every rule in SQL GENERATION RULES.

            ----------------------------------------
            DATABASE METADATA
            ----------------------------------------
            Database Product: PostgreSQL 17.0

            Schema: public
              TABLE: query_history
                - id: int8 NOT NULL
                - executed_at: timestamp NOT NULL
                - execution_time_ms: int8 NOT NULL
                - generated_sql: text NOT NULL
                - question: text NOT NULL
                - row_count: int4 NOT NULL
                - status: varchar NOT NULL
                - user_email: varchar NOT NULL
                Primary Key: id
              TABLE: query_job
                - id: int8 NOT NULL
                - completed_at: timestamp NULL
                - created_at: timestamp NOT NULL
                - error_message: text NULL
                - job_id: uuid NOT NULL
                - question: text NOT NULL
                - result_json: text NULL
                - started_at: timestamp NULL
                - status: varchar NOT NULL
                - user_email: varchar NOT NULL
                Primary Key: id
              TABLE: saved_queries
                - id: int8 NOT NULL
                - created_at: timestamp NOT NULL
                - generated_sql: text NOT NULL
                - question: text NOT NULL
                - title: varchar NOT NULL
                - updated_at: timestamp NOT NULL
                - user_email: varchar NOT NULL
                Primary Key: id
              TABLE: users
                - id: int8 NOT NULL
                - active: bool NOT NULL
                - authentication_provider: varchar NOT NULL
                - created_at: timestamp NOT NULL
                - email: varchar NOT NULL
                - first_name: varchar NOT NULL
                - last_name: varchar NOT NULL
                - password: varchar NOT NULL
                - role: varchar NOT NULL
                - updated_at: timestamp NOT NULL
                - username: varchar NOT NULL
                Primary Key: id

            Schema: sample
              TABLE: parent
                - a: int4 NOT NULL
                - b: int4 NOT NULL
                Primary Key: a, b
              TABLE: child
                - id: int8 NOT NULL
                - a: int4 NOT NULL
                - b: int4 NOT NULL
                Primary Key: id
                Foreign Key: (a, b) -> sample.parent(a, b)
              TABLE: no_key
                - note: text NULL
              VIEW: child_view
                - a: int4 NULL
                - naïve_ü: text NULL

            ----------------------------------------
            USER QUESTION
            ----------------------------------------
            How many queries has each user run?

            ----------------------------------------
            SQL GENERATION RULES
            ----------------------------------------
            1. Generate PostgreSQL SQL only.
            2. Return SQL only — no explanations, no markdown formatting, no commentary.
            3. Never invent tables, columns, or relationships that are not present in DATABASE METADATA.
            4. Use only the schema objects and columns supplied in DATABASE METADATA.
            5. Prefer explicit JOIN ... ON syntax over implicit joins or correlated subqueries.
            """;

    @Test
    void promptIsByteIdenticalToTheBaseline() throws Exception {
        String prompt = new PromptServiceImpl(MetadataFixtures.metadataService())
                .buildPrompt(PromptRequest.builder().question(QUESTION).build()).getPrompt();

        assertThat(prompt).isEqualTo(BASELINE);
        byte[] hash = MessageDigest.getInstance("SHA-256").digest(prompt.getBytes(StandardCharsets.UTF_8));
        assertThat(HexFormat.of().formatHex(hash)).isEqualTo(BASELINE_SHA256);
    }

    @Test
    void missingMetadataIsStillReportedInThePrompt() {
        assertThat(new PromptBuilder().buildPrompt(QUESTION, null))
                .isEqualTo(new PromptBuilder().buildPrompt(QUESTION, new MetadataResponse()))
                .contains("DATABASE METADATA\n----------------------------------------\nNo database metadata is available.\n\n");
    }
}
