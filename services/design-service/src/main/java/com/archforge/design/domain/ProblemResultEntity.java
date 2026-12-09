package com.archforge.design.domain;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.NoArgsConstructor;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import java.time.Instant;
import java.util.UUID;

/**
 * One scored problem submission.
 *
 * <p>Keyed by submission id, not by a generated key: a redelivered evaluation must not score
 * the same run twice, and a primary key on the submission makes the second write a constraint
 * violation rather than a duplicate row that silently doubles a leaderboard.
 *
 * <p>The rubric results are copied here rather than recomputed on read. The rubric can be
 * edited between runs (for a new problem revision), and a stored verdict has to keep showing
 * the criteria the run was actually measured against.
 */
@Entity
@Table(name = "problem_results", indexes = {
        @Index(name = "idx_problem_results_problem", columnList = "problemId, totalScore"),
        @Index(name = "idx_problem_results_user", columnList = "userId, createdAt")
})
@Getter
@NoArgsConstructor(access = lombok.AccessLevel.PROTECTED)
public class ProblemResultEntity {

    @Id
    @Column(name = "submission_id")
    private UUID submissionId;

    @Column(name = "problem_id", nullable = false)
    private UUID problemId;

    @Column(name = "user_id", nullable = false, length = 128)
    private String userId;

    @Column(name = "total_score", nullable = false)
    private int totalScore;

    @Column(name = "max_score", nullable = false)
    private int maxScore;

    @Column(nullable = false)
    private boolean passed;

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "rubric_results", nullable = false, columnDefinition = "jsonb")
    private String rubricResults;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    public static ProblemResultEntity score(UUID submissionId, UUID problemId, String userId,
                                            int totalScore, int maxScore, boolean passed,
                                            String rubricResultsJson) {
        ProblemResultEntity result = new ProblemResultEntity();
        result.submissionId = submissionId;
        result.problemId = problemId;
        result.userId = userId;
        result.totalScore = totalScore;
        result.maxScore = maxScore;
        result.passed = passed;
        result.rubricResults = rubricResultsJson == null ? "[]" : rubricResultsJson;
        result.createdAt = Instant.now();
        return result;
    }
}
