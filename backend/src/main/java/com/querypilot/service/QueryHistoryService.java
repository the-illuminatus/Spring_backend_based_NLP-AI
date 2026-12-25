package com.querypilot.service;

import com.querypilot.dto.response.QueryHistoryResponse;
import com.querypilot.entity.QueryStatus;

import java.util.List;

/**
 * Persists and retrieves {@link com.querypilot.entity.QueryHistory} for the
 * authenticated user. Responsible only for storage and retrieval — it never
 * generates, validates, or executes SQL. A user can only ever read or delete
 * their own history entries.
 */
public interface QueryHistoryService {

    /** Saves an entry owned by the currently authenticated user. */
    void save(String question, String generatedSql, long executionTimeMs, int rowCount, QueryStatus status);

    /**
     * Saves an entry owned by an explicitly given user. For asynchronous
     * workers, which have no security context.
     */
    void save(String ownerEmail, String question, String generatedSql, long executionTimeMs, int rowCount,
              QueryStatus status);

    List<QueryHistoryResponse> getCurrentUserHistory();

    QueryHistoryResponse getHistoryEntry(Long id);

    void deleteHistoryEntry(Long id);
}
