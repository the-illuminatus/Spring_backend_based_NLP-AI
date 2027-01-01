package com.querypilot.dto.response;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonRawValue;
import com.querypilot.query.job.QueryJob;
import com.querypilot.query.job.QueryJobStatus;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.LocalDateTime;
import java.util.UUID;

/**
 * Returned by {@code GET /api/v1/queries/{id}}. Shape adapts to the job state:
 * <ul>
 *   <li>{@code PENDING} / {@code RUNNING} — timestamps only.</li>
 *   <li>{@code COMPLETED} — {@link #result} carries the same execution payload
 *       shape as the V1 synchronous endpoint ({@code sql}, {@code columns},
 *       {@code rows}, {@code rowCount}, {@code executionTimeMs}).</li>
 *   <li>{@code FAILED} — {@link #errorMessage} carries a safe, user-facing
 *       message; never a raw provider or database error.</li>
 * </ul>
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@JsonInclude(JsonInclude.Include.NON_NULL)
public class QueryJobResponse {

    private UUID jobId;
    private QueryJobStatus status;
    private String question;
    private LocalDateTime createdAt;
    private LocalDateTime startedAt;
    private LocalDateTime completedAt;

    private String errorMessage;

    /** Raw JSON of the query result; emitted verbatim, only for COMPLETED. */
    @JsonRawValue
    private String result;

    public static QueryJobResponse of(QueryJob job) {
        return QueryJobResponse.builder()
                .jobId(job.getJobId())
                .status(job.getStatus())
                .question(job.getQuestion())
                .createdAt(job.getCreatedAt())
                .startedAt(job.getStartedAt())
                .completedAt(job.getCompletedAt())
                .errorMessage(job.getStatus() == QueryJobStatus.FAILED ? job.getErrorMessage() : null)
                .result(job.getStatus() == QueryJobStatus.COMPLETED ? job.getResultJson() : null)
                .build();
    }
}
