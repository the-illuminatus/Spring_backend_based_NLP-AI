package com.querypilot.dto.response;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * Provider-neutral response returned by {@link com.querypilot.client.LLMClient}.
 * Holds the model's generated text and neutral usage figures — no
 * provider-specific response shape (candidates, safety ratings, ...) escapes
 * the client implementation.
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class LLMResponse {

    private String content;

    /** The model that answered (aliases resolved when the provider reports it); {@code null} if unknown. */
    private String model;

    /** Token counts as reported by the provider; {@code null} if not reported. */
    private Integer promptTokens;
    private Integer outputTokens;
    /** May exceed prompt + output: some models also count internal reasoning tokens. */
    private Integer totalTokens;
}
