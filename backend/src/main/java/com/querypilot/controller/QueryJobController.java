package com.querypilot.controller;

import com.querypilot.constant.ApiConstants;
import com.querypilot.constant.ApplicationConstants;
import com.querypilot.dto.request.QueryJobRequest;
import com.querypilot.dto.response.ApiResponse;
import com.querypilot.dto.response.QueryJobAcceptedResponse;
import com.querypilot.dto.response.QueryJobResponse;
import com.querypilot.query.job.QueryJobService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.net.URI;

/**
 * Phase 2 asynchronous query API. Holds no business logic — delegates to
 * {@link QueryJobService}. Protected by the existing JWT authentication like
 * every non-{@code /auth} endpoint.
 *
 * <p>Separate from {@link QueryController}: the V1 synchronous endpoint
 * {@code POST /api/v1/query/generate} is unchanged and is not routed through
 * query jobs.
 */
@RestController
@RequestMapping(ApiConstants.API_BASE_PATH + "/queries")
@Tag(name = "Query Jobs (async)",
        description = "Submit a natural language question for asynchronous processing and poll for its result.")
public class QueryJobController {

    private final QueryJobService queryJobService;

    public QueryJobController(QueryJobService queryJobService) {
        this.queryJobService = queryJobService;
    }

    @PostMapping
    @Operation(summary = "Create an asynchronous query job",
            description = "Validates the question, creates a PENDING job, hands it to the active transport "
                    + "(in-process executor by default, or RabbitMQ when querypilot.messaging.enabled=true), "
                    + "and returns 202 Accepted with the job id. The generated SQL and result are not returned "
                    + "here — poll GET /api/v1/queries/{id}.")
    public ResponseEntity<ApiResponse<QueryJobAcceptedResponse>> create(
            @Valid @RequestBody QueryJobRequest request) {

        QueryJobAcceptedResponse accepted = queryJobService.submit(request.getQuestion());

        return ResponseEntity.accepted()
                .location(URI.create(accepted.getStatusUrl()))
                .body(ApiResponse.success(ApplicationConstants.QUERY_JOB_ACCEPTED_MESSAGE, accepted));
    }

    @GetMapping("/{id}")
    @Operation(summary = "Get the current state of a query job",
            description = "PENDING / RUNNING return timestamps only; COMPLETED includes the query result; "
                    + "FAILED includes a safe error message.")
    public ResponseEntity<ApiResponse<QueryJobResponse>> get(@PathVariable("id") String id) {
        return ResponseEntity.ok(ApiResponse.success(queryJobService.getOwnedJob(id)));
    }
}
