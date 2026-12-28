package com.querypilot.rag;

import com.querypilot.client.LLMClient;
import com.querypilot.config.RagProperties;
import com.querypilot.dto.request.LLMRequest;
import com.querypilot.dto.response.LLMResponse;
import com.querypilot.dto.response.PromptResponse;
import com.querypilot.service.PromptService;
import com.querypilot.validator.DefaultSQLValidator;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** The response-size limit applies to the copy of the prompt in the response, never to what the model gets. */
class RagPreviewServiceTest {

    private static final int LIMIT = RagPreviewService.MAX_PROMPT_CHARS_IN_RESPONSE;
    private static final String FINAL_RULE = "FINAL SAFETY RULE";

    private final LLMClient llmClient = mock(LLMClient.class);

    private RagPreviewResponse previewWithPrompt(String prompt) {
        KnowledgeRetriever retriever = mock(KnowledgeRetriever.class);
        PromptService promptService = mock(PromptService.class);
        when(retriever.retrieve(any())).thenReturn(List.of());
        when(promptService.buildAugmentedPrompt(any(), any()))
                .thenReturn(PromptResponse.builder().prompt(prompt).build());
        when(llmClient.generate(any())).thenReturn(LLMResponse.builder().content("SELECT 1").build());
        return new RagPreviewService(retriever, promptService, llmClient, new DefaultSQLValidator(), new RagProperties())
                .preview(new RagPreviewRequest("q", true));
    }

    private String promptSentToModel() {
        ArgumentCaptor<LLMRequest> sent = ArgumentCaptor.forClass(LLMRequest.class);
        verify(llmClient).generate(sent.capture());
        return sent.getValue().getPrompt();
    }

    @Test
    void modelGetsTheFullPromptWhenTheResponseCopyIsCut() {
        String prompt = "s".repeat(LIMIT) + FINAL_RULE;

        RagPreviewResponse response = previewWithPrompt(prompt);

        assertThat(promptSentToModel()).isEqualTo(prompt).endsWith(FINAL_RULE);
        assertThat(response.promptTruncated()).isTrue();
        assertThat(response.prompt()).hasSize(LIMIT).doesNotContain(FINAL_RULE);
    }

    @Test
    void promptAtTheLimitIsNotCut() {
        String prompt = "s".repeat(LIMIT);

        RagPreviewResponse response = previewWithPrompt(prompt);

        assertThat(response.promptTruncated()).isFalse();
        assertThat(response.prompt()).isEqualTo(prompt);
    }
}
