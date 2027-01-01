package com.querypilot.query.job;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Optional;
import java.util.UUID;

/**
 * Persistence access for {@link QueryJob}.
 */
public interface QueryJobRepository extends JpaRepository<QueryJob, Long> {

    Optional<QueryJob> findByJobId(UUID jobId);
}
