package com.querypilot.query.job;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.PrePersist;
import jakarta.persistence.Table;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;

import java.time.LocalDateTime;
import java.util.UUID;

/**
 * Persistent record of one asynchronous NL2SQL query request, owned by the
 * user who submitted it. Consistent with {@link com.querypilot.entity.QueryHistory}:
 * synthetic {@code IDENTITY} primary key, ownership by user email, timestamps
 * managed via lifecycle callbacks.
 *
 * <p>State is only ever changed through {@link #markRunning()},
 * {@link #markCompleted(String)} and {@link #markFailed(String)}, each of which
 * enforces {@link QueryJobStatus#canTransitionTo(QueryJobStatus)} — there is no
 * public setter for {@code status}, so application code cannot move a job
 * backwards (e.g. {@code COMPLETED -> RUNNING}).
 */
@Entity
@Table(name = "query_job")
@Getter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class QueryJob {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    /** Public identifier used in the API ({@code /api/v1/queries/{jobId}}). */
    @Column(name = "job_id", nullable = false, unique = true, updatable = false)
    private UUID jobId;

    @Column(name = "user_email", nullable = false, length = 150, updatable = false)
    private String userEmail;

    @Column(nullable = false, columnDefinition = "TEXT", updatable = false)
    private String question;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 20)
    private QueryJobStatus status;

    /** JSON representation of the query result, populated only for COMPLETED. */
    @Column(name = "result_json", columnDefinition = "TEXT")
    private String resultJson;

    /** Safe, user-facing message, populated only for FAILED. */
    @Column(name = "error_message", columnDefinition = "TEXT")
    private String errorMessage;

    @Column(name = "created_at", nullable = false, updatable = false)
    private LocalDateTime createdAt;

    @Column(name = "started_at")
    private LocalDateTime startedAt;

    @Column(name = "completed_at")
    private LocalDateTime completedAt;

    @PrePersist
    void onCreate() {
        if (this.createdAt == null) {
            this.createdAt = LocalDateTime.now();
        }
        if (this.status == null) {
            this.status = QueryJobStatus.PENDING;
        }
    }

    public void markRunning() {
        transitionTo(QueryJobStatus.RUNNING);
        this.startedAt = LocalDateTime.now();
    }

    public void markCompleted(String resultJson) {
        transitionTo(QueryJobStatus.COMPLETED);
        this.resultJson = resultJson;
        this.completedAt = LocalDateTime.now();
    }

    public void markFailed(String safeErrorMessage) {
        transitionTo(QueryJobStatus.FAILED);
        this.errorMessage = safeErrorMessage;
        this.completedAt = LocalDateTime.now();
    }

    private void transitionTo(QueryJobStatus target) {
        if (this.status == null || !this.status.canTransitionTo(target)) {
            throw new IllegalStateException(
                    "Illegal query job transition: " + this.status + " -> " + target);
        }
        this.status = target;
    }
}
