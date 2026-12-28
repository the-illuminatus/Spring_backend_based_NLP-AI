package com.querypilot.rag;

import com.querypilot.constant.ApiConstants;
import com.querypilot.constant.ApplicationConstants;
import com.querypilot.dto.response.ApiResponse;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Exposes the RAG preview. Exists only when {@code querypilot.rag.enabled=true}. Protected by the
 * existing JWT authentication like every non-{@code /auth} endpoint.
 */
@RestController
@RequestMapping(ApiConstants.API_BASE_PATH + "/rag")
@ConditionalOnProperty(prefix = "querypilot.rag", name = "enabled", havingValue = "true")
@Tag(name = "RAG Preview", description = "Compares SQL generation with and without retrieved business knowledge.")
public class RagPreviewController {

    private final RagPreviewService ragPreviewService;

    public RagPreviewController(RagPreviewService ragPreviewService) {
        this.ragPreviewService = ragPreviewService;
    }

    @PostMapping("/preview")
    @Operation(summary = "Generate and check SQL for a question without executing it",
            description = "useKnowledge=true adds retrieved business knowledge to the prompt; false uses the "
                    + "traditional prompt. The SQL is never executed and nothing is saved to query history.")
    public ResponseEntity<ApiResponse<RagPreviewResponse>> preview(@Valid @RequestBody RagPreviewRequest request) {
        return ResponseEntity.ok(ApiResponse.success(ApplicationConstants.RAG_PREVIEW_SUCCESS_MESSAGE,
                ragPreviewService.preview(request)));
    }
}
