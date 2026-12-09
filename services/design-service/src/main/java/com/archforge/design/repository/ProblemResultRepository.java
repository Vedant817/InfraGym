package com.archforge.design.repository;

import com.archforge.design.domain.ProblemResultEntity;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** Scored problem runs. One row per submission, enforced by the primary key. */
public interface ProblemResultRepository extends JpaRepository<ProblemResultEntity, UUID> {

    Optional<ProblemResultEntity> findBySubmissionId(UUID submissionId);

    List<ProblemResultEntity> findByProblemIdOrderByTotalScoreDescCreatedAtAsc(UUID problemId,
                                                                             Pageable pageable);

    List<ProblemResultEntity> findByUserIdOrderByCreatedAtDesc(String userId, Pageable pageable);

    long countByProblemId(UUID problemId);

    long countByProblemIdAndPassedTrue(UUID problemId);

    long countByUserId(String userId);
}
