package com.querypilot.query.job;

import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.LocalDateTime;
import java.util.Optional;
import java.util.UUID;

/**
 * Persistence access for {@link QueryJob}.
 */
public interface QueryJobRepository extends JpaRepository<QueryJob, Long> {

    Optional<QueryJob> findByJobId(UUID jobId);

    /**
     * Loads a job and locks its row ({@code SELECT … FOR UPDATE}) until the
     * surrounding transaction ends, so that checking the state and writing the
     * next one cannot interleave with another worker or instance.
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT j FROM QueryJob j WHERE j.jobId = :jobId")
    Optional<QueryJob> findByJobIdForUpdate(@Param("jobId") UUID jobId);

    /**
     * Atomically claims a job for processing: {@code PENDING → RUNNING} in a
     * single conditional {@code UPDATE}. The database row lock guarantees that,
     * of any number of workers racing on the same job, at most one sees an
     * update count of {@code 1}; every other caller gets {@code 0}.
     *
     * <p>This is the same transition {@link QueryJob#markRunning()} performs,
     * enforced by the {@code WHERE} clause instead of in memory. Must run inside
     * a transaction. The persistence context is cleared afterwards so a
     * subsequent read sees the new state.
     *
     * @return {@code 1} if this caller claimed the job, otherwise {@code 0}
     */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("UPDATE QueryJob j SET j.status = :running, j.startedAt = :startedAt "
            + "WHERE j.jobId = :jobId AND j.status = :pending")
    int claimPending(@Param("jobId") UUID jobId,
                     @Param("startedAt") LocalDateTime startedAt,
                     @Param("pending") QueryJobStatus pending,
                     @Param("running") QueryJobStatus running);
}
