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

    /**
     * Attempts and solves for a page of problems in one query.
     *
     * The catalog used to run two counts per row -- 2N+1 queries for N problems --
     * which is invisible with ten problems and is the catalog's whole cost at a
     * few hundred concurrent readers.
     */
    @org.springframework.data.jpa.repository.Query("""
            SELECT r.problemId, COUNT(r),
                   SUM(CASE WHEN r.passed = true THEN 1 ELSE 0 END)
            FROM ProblemResultEntity r
            WHERE r.problemId IN :problemIds
            GROUP BY r.problemId
            """)
    /**
     * The distinct days a user had a scored run, for the profile streak.
     * Native because casting an instant to a date is not portable in JPQL.
     */
    @org.springframework.data.jpa.repository.Query(value = "SELECT DISTINCT CAST(created_at AS date) FROM problem_results WHERE user_id = :userId", nativeQuery = true)
    java.util.List<java.sql.Date> activeDays(
            @org.springframework.data.repository.query.Param("userId") String userId);

    java.util.List<Object[]> countsByProblemIds(
            @org.springframework.data.repository.query.Param("problemIds")
            java.util.Collection<UUID> problemIds);
}
