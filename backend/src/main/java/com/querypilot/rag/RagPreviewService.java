package com.querypilot.rag;

import com.querypilot.client.LLMClient;
import com.querypilot.config.RagProperties;
import com.querypilot.constant.ApplicationConstants;
import com.querypilot.dto.request.LLMRequest;
import com.querypilot.dto.request.PromptRequest;
import com.querypilot.dto.response.LLMResponse;
import com.querypilot.dto.response.PromptResponse;
import com.querypilot.exception.InvalidSqlException;
import com.querypilot.service.PromptService;
import com.querypilot.validator.SQLValidator;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;

import java.util.List;

/**
 * Generates SQL for a question with or without retrieved knowledge, so the two can be compared.
 * <p>
 * Deliberately has no access to {@code QueryExecutionService}, {@code QueryHistoryService} or
 * {@code QueryService}: a preview cannot execute SQL or write history. A failed embedding or
 * generation call propagates (HTTP 502); there is no fallback to the traditional prompt, which would
 * make a comparison misleading.
 */
@Service
@ConditionalOnProperty(prefix = "querypilot.rag", name = "enabled", havingValue = "true")
public class RagPreviewService {

    static final int MAX_PROMPT_CHARS_IN_RESPONSE = 20_000;

    private final KnowledgeRetriever retriever;
    private final PromptService promptService;
    private final LLMClient llmClient;
    private final SQLValidator sqlValidator;
    private final RagProperties ragProperties;

    public RagPreviewService(KnowledgeRetriever retriever, PromptService promptService, LLMClient llmClient,
                             SQLValidator sqlValidator, RagProperties ragProperties) {
        this.retriever = retriever;
        this.promptService = promptService;
        this.llmClient = llmClient;
        this.sqlValidator = sqlValidator;
        this.ragProperties = ragProperties;
    }

    public RagPreviewResponse preview(RagPreviewRequest request) {
        PromptRequest promptRequest = PromptRequest.builder().question(request.question()).build();
        List<RetrievedChunk> retrieved = List.of();
        PromptResponse promptResponse;
        if (request.useKnowledge()) {
            retrieved = retriever.retrieve(request.question());
            promptResponse = promptService.buildAugmentedPrompt(promptRequest,
                    retrieved.stream().map(RetrievedChunk::chunk).toList());
        } else {
            promptResponse = promptService.buildPrompt(promptRequest);
        }
        String prompt = promptResponse.getPrompt();
        LLMResponse generated = llmClient.generate(LLMRequest.builder().prompt(prompt).build());

        boolean truncated = prompt.length() > MAX_PROMPT_CHARS_IN_RESPONSE;
        return new RagPreviewResponse(
                request.question(),
                request.useKnowledge(),
                retrieved.stream().map(RagPreviewService::toSource).toList(),
                truncated ? prompt.substring(0, MAX_PROMPT_CHARS_IN_RESPONSE) : prompt,
                truncated,
                generated.getContent(),
                validate(generated.getContent()),
                new RagPreviewResponse.Tokens(generated.getPromptTokens(), generated.getOutputTokens(),
                        generated.getTotalTokens()),
                new RagPreviewResponse.Models(generated.getModel(),
                        request.useKnowledge() ? ragProperties.getEmbeddingModel() : null),
                false);
    }

    /** A rejection is a result to show, not an error: the rejected SQL is what the caller wants to see. */
    private RagPreviewResponse.Validation validate(String sql) {
        String rejection = null;
        try {
            sqlValidator.validate(sql);
        } catch (InvalidSqlException ex) {
            rejection = ex.getMessage();
        }
        return new RagPreviewResponse.Validation(rejection == null, rejection,
                ApplicationConstants.SQL_VALIDATION_SCOPE_NOTE);
    }

    private static RagPreviewResponse.Source toSource(RetrievedChunk retrieved) {
        KnowledgeChunk chunk = retrieved.chunk();
        return new RagPreviewResponse.Source(chunk.id(), chunk.type(), chunk.title(), retrieved.score());
    }
}
