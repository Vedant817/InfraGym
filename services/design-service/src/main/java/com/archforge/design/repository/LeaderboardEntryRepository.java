package com.archforge.design.repository;

import com.archforge.design.domain.LeaderboardEntryEntity;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** Best score per user per problem, and the global ranking folded from it. */
public interface LeaderboardEntryRepository
        extends JpaRepository<LeaderboardEntryEntity, LeaderboardEntryEntity.Key> {

    /**
     * The read-modify-write of one entry.
     *
     * <p>Two evaluations for the same user and problem can be consumed concurrently by two
     * listener threads. Without the row lock both read the same best score and the later
     * write erases the earlier attempt count; with it the second waits and folds in.
     */
    @Lock(jakarta.persistence.LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT e FROM LeaderboardEntryEntity e WHERE e.problemId = :problemId AND e.userId = :userId")
    Optional<LeaderboardEntryEntity> findForUpdate(@Param("problemId") UUID problemId,
                                                    @Param("userId") String userId);

    List<LeaderboardEntryEntity> findByProblemIdOrderByBestScoreDescUpdatedAtAsc(
            UUID problemId, Pageable pageable);

    List<LeaderboardEntryEntity> findByUserIdOrderByBestScoreDesc(String userId);

    /** Ranks users across every problem they have attempted. */
    @Query("""
            SELECT e.userId AS userId,
                   SUM(e.bestScore) AS totalScore,
                   SUM(CASE WHEN e.firstSolvedAt IS NOT NULL THEN 1 ELSE 0 END) AS solved,
                   COUNT(e) AS attempted,
                   SUM(e.attempts) AS attempts
            FROM LeaderboardEntryEntity e
            GROUP BY e.userId
            ORDER BY SUM(CASE WHEN e.firstSolvedAt IS NOT NULL THEN 1 ELSE 0 END) DESC,
                     SUM(e.bestScore) DESC, e.userId ASC
            """)
    List<GlobalRanking> globalRanking(Pageable pageable);

    /** One row of the global ranking aggregate. */
    interface GlobalRanking {
        String getUserId();

        long getTotalScore();

        long getSolved();

        long getAttempted();

        long getAttempts();
    }
}
