package com.archforge.design.domain;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.IdClass;
import jakarta.persistence.Index;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.NoArgsConstructor;

import java.io.Serializable;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/**
 * A user's best score on one problem.
 *
 * <p>Denormalised on purpose: the leaderboard is read far more often than it changes, and
 * ranking by aggregating every historical run on each page load is how a leaderboard becomes
 * the slowest page on the site. It is folded from {@link ProblemResultEntity} inside the same
 * transaction that stores a result, so it can never disagree with the runs it summarises.
 */
@Entity
@Table(name = "leaderboard_entries", indexes = {
        @Index(name = "idx_leaderboard_problem", columnList = "problemId, bestScore"),
        @Index(name = "idx_leaderboard_user", columnList = "userId, bestScore")
})
@IdClass(LeaderboardEntryEntity.Key.class)
@Getter
@NoArgsConstructor(access = lombok.AccessLevel.PROTECTED)
public class LeaderboardEntryEntity {

    @Id
    @Column(name = "problem_id")
    private UUID problemId;

    @Id
    @Column(name = "user_id", length = 128)
    private String userId;

    @Column(name = "best_score", nullable = false)
    private int bestScore;

    @Column(name = "best_submission_id", nullable = false)
    private UUID bestSubmissionId;

    @Column(nullable = false)
    private int attempts;

    /** When the user first reached the passing score, if they ever did. */
    @Column(name = "first_solved_at")
    private Instant firstSolvedAt;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    public static LeaderboardEntryEntity first(UUID problemId, String userId,
                                               int score, UUID submissionId,
                                               boolean passed) {
        LeaderboardEntryEntity entry = new LeaderboardEntryEntity();
        entry.problemId = problemId;
        entry.userId = userId;
        entry.bestScore = score;
        entry.bestSubmissionId = submissionId;
        entry.attempts = 1;
        entry.updatedAt = Instant.now();
        entry.firstSolvedAt = passed ? entry.updatedAt : null;
        return entry;
    }

    /**
     * Folds one more scored run in.
     *
     * <p>The best score is kept, not the latest: a user who solved a problem once and then
     * experimented with a worse design did not get worse at it. A tie keeps the earlier
     * achiever's submission, which is what makes equal scores rank by who got there first.
     */
    public void record(int score, UUID submissionId, boolean passed) {
        this.attempts += 1;
        this.updatedAt = Instant.now();
        if (score > bestScore) {
            bestScore = score;
            bestSubmissionId = submissionId;
        }
        if (passed && firstSolvedAt == null) {
            firstSolvedAt = updatedAt;
        }
    }

    /** The composite key JPA needs for the two-column primary key. */
    public static class Key implements Serializable {
        private UUID problemId;
        private String userId;

        public Key() {
        }

        public Key(UUID problemId, String userId) {
            this.problemId = problemId;
            this.userId = userId;
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) {
                return true;
            }
            if (!(o instanceof Key other)) {
                return false;
            }
            return Objects.equals(problemId, other.problemId)
                    && Objects.equals(userId, other.userId);
        }

        @Override
        public int hashCode() {
            return Objects.hash(problemId, userId);
        }
    }
}
