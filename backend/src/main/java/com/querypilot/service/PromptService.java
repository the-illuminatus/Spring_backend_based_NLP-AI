package com.querypilot.service;

import com.querypilot.dto.request.PromptRequest;
import com.querypilot.dto.response.PromptResponse;
import com.querypilot.rag.KnowledgeChunk;

import java.util.List;

/**
 * Builds structured NL2SQL prompts from a user's natural language question.
 * Composes {@link MetadataService} output with
 * {@link com.querypilot.prompt.PromptBuilder} — never calls an AI model,
 * generates SQL, or persists anything.
 */
public interface PromptService {

    PromptResponse buildPrompt(PromptRequest request);

    /**
     * Builds the knowledge-augmented prompt (RAG-1): the same full schema as {@link #buildPrompt},
     * plus the given reviewed knowledge. {@link #buildPrompt} itself is not affected by RAG.
     */
    PromptResponse buildAugmentedPrompt(PromptRequest request, List<KnowledgeChunk> knowledge);
}
