package com.querypilot.service;

import com.querypilot.dto.request.QueryRequest;
import com.querypilot.dto.response.QueryExecutionResponse;

/**
 * Orchestrates the full NL2SQL flow for a user's natural language question:
 * builds a prompt, generates SQL via {@link com.querypilot.client.LLMClient},
 * validates it through {@link com.querypilot.validator.SQLValidator}, and
 * executes it via {@link QueryExecutionService}. There is no code path that
 * executes SQL without first passing validation.
 */
public interface QueryService {

    /**
     * Runs the pipeline for the currently authenticated user (request thread).
     * Query history is attributed to the user in the security context.
     */
    QueryExecutionResponse executeQuery(QueryRequest request);

    /**
     * Runs the pipeline on behalf of an explicitly given owner. Used by
     * asynchronous workers, which have no security context: history is
     * attributed to {@code ownerEmail} (the persisted job owner), never to
     * whatever happens to be in the worker thread's security context.
     */
    QueryExecutionResponse executeQuery(QueryRequest request, String ownerEmail);
}
