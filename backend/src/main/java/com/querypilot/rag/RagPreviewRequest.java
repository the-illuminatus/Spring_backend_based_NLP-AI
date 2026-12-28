package com.querypilot.rag;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/**
 * Payload for {@code POST /api/v1/rag/preview}.
 *
 * @param useKnowledge {@code true} (also when omitted): retrieve knowledge and add it to the prompt;
 *                     {@code false}: use the traditional prompt
 */
public record RagPreviewRequest(
        @NotBlank(message = "Question is required.")
        @Size(max = MAX_QUESTION_LENGTH, message = "Question must be at most " + MAX_QUESTION_LENGTH + " characters.")
        String question,
        Boolean useKnowledge) {

    public static final int MAX_QUESTION_LENGTH = 1000;

    public RagPreviewRequest {
        // A primitive would make Jackson 3 reject a request that omits the field.
        useKnowledge = useKnowledge == null || useKnowledge;
    }
}
