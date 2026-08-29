package com.querypilot.dto.request;

import jakarta.validation.constraints.NotBlank;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * Payload for creating an asynchronous query job via
 * {@code POST /api/v1/queries}.
 * <p>
 * Kept separate from {@link QueryRequest} so the asynchronous API and the V1
 * synchronous API can evolve independently. Applies the same question
 * validation the V1 API applies today.
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class QueryJobRequest {

    @NotBlank(message = "Question is required.")
    private String question;
}
