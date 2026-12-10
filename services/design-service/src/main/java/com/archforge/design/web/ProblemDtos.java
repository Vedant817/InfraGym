package com.archforge.design.web;

import com.archforge.design.problems.RubricCriterion;
import com.archforge.design.problems.RubricOutcome;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * The problem library's wire shapes.
 *
 * <p>Separate from {@link Dtos} because this is a distinct surface: everything here is
 * catalog-facing and only {@link ProblemDetail} is owner-aware. Kept as records for the same
 * reason as the rest: the API changes only when a field here is edited.
 */
public final class ProblemDtos {

    private ProblemDtos() {
    }

    /** What an author sends to create or rewrite a problem. */
    public record ProposalRequest(
            String title,
            String slug,
            String summary,
            String statement,
            String difficulty,
            List<String> tags,
            String scenario,
            Object starterTopology,
            List<RubricCriterion> rubric,
            Integer passingScore,
            Integer timeLimitSeconds) {
    }

    /** A reviewer's decision on a proposal. */
    public record ReviewRequest(String decision, String notes) {
    }

    /** A row in the catalog. */
    public record ProblemSummary(
            UUID id,
            String slug,
            String title,
            String summary,
            String difficulty,
            List<String> tags,
            String scenario,
            String status,
            String authorId,
            String authorName,
            Instant publishedAt,
            Instant updatedAt,
            long attempts,
            long solved) {
    }

    /** The problem page: the whole brief, plus the caller's own standing on it. */
    public record ProblemDetail(
            UUID id,
            String slug,
            String title,
            String summary,
            String statement,
            String difficulty,
            List<String> tags,
            String scenario,
            String status,
            String authorId,
            String authorName,
            Object starterTopology,
            List<RubricCriterion> rubric,
            int passingScore,
            int timeLimitSeconds,
            String reviewNotes,
            Instant publishedAt,
            Instant createdAt,
            Instant updatedAt,
            long attempts,
            long solved,
            Integer myBestScore,
            boolean mySolved) {
    }

    /** One row of a problem's leaderboard. */
    public record LeaderboardRow(
            int rank,
            String userId,
            int bestScore,
            int attempts,
            Instant firstSolvedAt,
            Instant updatedAt) {
    }

    /** One row of the cross-problem leaderboard. */
    public record GlobalRow(
            int rank,
            String userId,
            long totalScore,
            long solved,
            long attempted,
            long attempts) {
    }

    /** A scored run, as the run page shows it. */
    public record ProblemResultView(
            UUID submissionId,
            UUID problemId,
            int totalScore,
            int maxScore,
            boolean passed,
            List<RubricOutcome> criteria,
            Instant createdAt) {
    }

    /** One discussion post, as the problem page renders it. */
    public record PostView(UUID id, String authorId, String authorName, String body,
                           Instant createdAt) {
    }

    /** A new discussion post. */
    public record CreatePostRequest(String body) {
    }

    /** A tag a user wants to add to a problem. */
    public record AddTagRequest(String tag) {
    }

    /** Aggregate counts for the catalog header. */
    public record CatalogStats(long published, long inReview, long draft) {
    }

    /** A user's standing on one problem. */
    public record ProfileBest(
            UUID problemId,
            String slug,
            String title,
            String difficulty,
            int bestScore,
            int attempts,
            Instant firstSolvedAt) {
    }

    /** One scored run in a user's history. */
    public record ProfileRun(
            UUID submissionId,
            UUID problemId,
            String slug,
            String title,
            int totalScore,
            boolean passed,
            Instant createdAt) {
    }

    /** Everything a profile page shows about the signed-in user. */
    public record ProfileView(
            String username,
            long solved,
            long attempted,
            long totalScore,
            long runs,
            java.util.List<ProfileBest> best,
            java.util.List<ProfileRun> recentRuns,
            int currentStreak,
            int longestStreak,
            int activeDays,
            /** ISO dates of the days with a scored run, oldest first, for the calendar. */
            java.util.List<String> activeDayDates) {
    }
}
