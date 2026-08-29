package com.querypilot.dto.response;

import com.querypilot.query.job.QueryJob;
import com.querypilot.query.job.QueryJobStatus;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.LocalDateTime;
import java.util.UUID;

/**
 * Returned by {@code POST /api/v1/queries} (HTTP 202). Carries only what the
 * client needs to start polling — deliberately no generated SQL and no query
 * result.
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class QueryJobAcceptedResponse {

    private UUID jobId;
    private QueryJobStatus status;
    private LocalDateTime createdAt;
    private String statusUrl;

    public static QueryJobAcceptedResponse of(QueryJob job, String statusUrl) {
        return QueryJobAcceptedResponse.builder()
                .jobId(job.getJobId())
                .status(job.getStatus())
                .createdAt(job.getCreatedAt())
                .statusUrl(statusUrl)
                .build();
    }
}
