package com.archforge.design.domain;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.PrePersist;
import jakarta.persistence.PreUpdate;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.NoArgsConstructor;
import org.hibernate.annotations.GeneratedColumn;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import java.time.Instant;
import java.util.Locale;
import java.util.UUID;

/**
 * A system-design challenge.
 *
 * <p>The brief is one document: statement, constraints, starter topology and rubric are read
 * together when a problem page opens, so they are columns on this row rather than tables
 * joined per request. The rubric is stored as JSON and parsed by the scorer; its shape is
 * documented on {@code com.archforge.design.problems.RubricCriterion}.
 *
 * <p>Publishing is a state change, not a boolean. A proposal that was rejected has to be
 * distinguishable from one that was never sent, and an archived problem from a draft -- and
 * the author has to be able to edit the first two again.
 */
@Entity
@Table(name = "problems", indexes = {
        @Index(name = "idx_problems_author", columnList = "authorId, updatedAt"),
        @Index(name = "idx_problems_status", columnList = "status, updatedAt")
})
@Getter
@NoArgsConstructor(access = lombok.AccessLevel.PROTECTED)
public class ProblemEntity {

    /** The author recorded for the built-in catalog. Never a real account. */
    public static final String SYSTEM_AUTHOR = "archforge";

    @Id
    private UUID id;

    @Column(nullable = false, unique = true, length = 128)
    private String slug;

    @Column(nullable = false)
    private String title;

    @Column(columnDefinition = "text")
    private String summary;

    @Column(nullable = false, columnDefinition = "text")
    private String statement;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 16)
    private ProblemDifficulty difficulty;

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(nullable = false, columnDefinition = "jsonb")
    private String tags = "[]";

    @Column(nullable = false, length = 64)
    private String scenario = "normal";

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "starter_topology", columnDefinition = "jsonb")
    private String starterTopology;

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(nullable = false, columnDefinition = "jsonb")
    private String rubric = "[]";

    @Column(name = "passing_score", nullable = false)
    private int passingScore = 70;

    @Column(name = "time_limit_seconds", nullable = false)
    private int timeLimitSeconds;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 16)
    private ProblemStatus status = ProblemStatus.DRAFT;

    @Column(name = "author_id", nullable = false, length = 128)
    private String authorId;

    @Column(name = "author_name", length = 128)
    private String authorName;

    @Column(name = "review_notes", columnDefinition = "text")
    private String reviewNotes;

    @Column(name = "published_at")
    private Instant publishedAt;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    /**
     * The catalog's full-text index, computed by Postgres from the fields a reader sees.
     *
     * <p>Title and tags are weighted A and the summary B, so a tag hit outranks a passing
     * mention in a summary. It is generated, never written: the column exists only because
     * the catalog query references it by name, and the JPA slice builds its schema from
     * this mapping -- the expression is exactly the one V11 installs, which is the price
     * of exercising the real query without Flyway. Keeping the Java side read-only means
     * a stale in-memory value can never overwrite the database's.
     */
    @GeneratedColumn("setweight(to_tsvector('english', coalesce(title, '')), 'A') "
            + "|| setweight(to_tsvector('english', coalesce(tags, '[]'::jsonb)::text), 'A') "
            + "|| setweight(to_tsvector('english', coalesce(summary, '')), 'B')")
    @Column(name = "search_vector", columnDefinition = "tsvector",
            insertable = false, updatable = false)
    private String searchVector;

    /**
     * Turns arbitrary text into the identifier a URL can carry.
     *
     * <p>Lowercased ASCII letters and digits with single dashes. Anything else collapses to a
     * dash, which is why the result is trimmed and de-duplicated -- "Design:  URL  Shortener!"
     * must become {@code design-url-shortener}, not {@code design---url--shortener-}.
     */
    public static String slugify(String title) {
        if (title == null) {
            return "";
        }
        String slug = title.toLowerCase(Locale.ROOT)
                .replaceAll("[^a-z0-9]+", "-")
                .replaceAll("^-+|-+$", "");
        return slug.length() > 120 ? slug.substring(0, 120).replaceAll("-+$", "") : slug;
    }

    public static ProblemEntity proposal(String slug, String title, String summary,
                                         String statement, ProblemDifficulty difficulty,
                                         String tagsJson, String scenario,
                                         String starterTopologyJson, String rubricJson,
                                         int passingScore, int timeLimitSeconds,
                                         String authorId, String authorName) {
        if (slug == null || slug.isBlank()) {
            throw new IllegalArgumentException("A problem needs a slug");
        }
        if (title == null || title.isBlank()) {
            throw new IllegalArgumentException("A problem needs a title");
        }
        if (statement == null || statement.isBlank()) {
            throw new IllegalArgumentException("A problem needs a statement");
        }
        if (authorId == null || authorId.isBlank()) {
            throw new IllegalArgumentException("A problem must have an author");
        }
        ProblemEntity problem = new ProblemEntity();
        problem.id = UUID.randomUUID();
        problem.authorId = authorId;
        problem.authorName = authorName;
        problem.createdAt = Instant.now();
        problem.status = ProblemStatus.DRAFT;
        problem.rewrite(slug, title, summary, statement, difficulty, tagsJson, scenario,
                starterTopologyJson, rubricJson, passingScore, timeLimitSeconds);
        return problem;
    }

    /**
     * Replaces the brief.
     *
     * <p>Refused once the problem is published: submissions were scored against the rubric
     * that was live at the time, and editing it afterwards would make the leaderboard compare
     * runs measured against different rules. A corrected problem is a new proposal.
     */
    public void rewrite(String slug, String title, String summary, String statement,
                        ProblemDifficulty difficulty, String tagsJson, String scenario,
                        String starterTopologyJson, String rubricJson, int passingScore,
                        int timeLimitSeconds) {
        if (!status.isEditable()) {
            throw new IllegalStateException(
                    "Problem " + id + " is " + status + "; only DRAFT or REJECTED problems can be edited");
        }
        if (slug == null || slug.isBlank()) {
            throw new IllegalArgumentException("A problem needs a slug");
        }
        if (title == null || title.isBlank()) {
            throw new IllegalArgumentException("A problem needs a title");
        }
        if (statement == null || statement.isBlank()) {
            throw new IllegalArgumentException("A problem needs a statement");
        }
        if (passingScore < 0 || passingScore > 100) {
            throw new IllegalArgumentException("passingScore must be between 0 and 100");
        }
        this.slug = slug;
        this.title = title.trim();
        this.summary = summary;
        this.statement = statement;
        this.difficulty = difficulty == null ? ProblemDifficulty.MEDIUM : difficulty;
        this.tags = tagsJson == null ? "[]" : tagsJson;
        this.scenario = scenario == null || scenario.isBlank() ? "normal" : scenario;
        this.starterTopology = starterTopologyJson;
        this.rubric = rubricJson == null ? "[]" : rubricJson;
        this.passingScore = passingScore;
        this.timeLimitSeconds = Math.max(0, timeLimitSeconds);
    }

    /** Author action: hand the proposal to a reviewer. */
    public void submitForReview() {
        if (status != ProblemStatus.DRAFT && status != ProblemStatus.REJECTED) {
            throw new IllegalStateException("Only a draft or a rejected problem can be resubmitted");
        }
        this.status = ProblemStatus.IN_REVIEW;
        this.reviewNotes = null;
    }

    /** Reviewer action: make it solvable. */
    public void publish(String reviewerNotes) {
        if (status != ProblemStatus.IN_REVIEW) {
            throw new IllegalStateException("Only a problem in review can be published");
        }
        this.status = ProblemStatus.PUBLISHED;
        this.publishedAt = Instant.now();
        this.reviewNotes = reviewerNotes;
    }

    /** Reviewer action: send it back to the author with a reason. */
    public void reject(String reviewerNotes) {
        if (status != ProblemStatus.IN_REVIEW) {
            throw new IllegalStateException("Only a problem in review can be rejected");
        }
        this.status = ProblemStatus.REJECTED;
        this.reviewNotes = reviewerNotes;
    }

    /** Author or reviewer action: take it out of the catalog. */
    public void archive() {
        this.status = ProblemStatus.ARCHIVED;
    }

    public boolean authoredBy(String candidate) {
        return authorId != null && authorId.equals(candidate);
    }

    /**
     * Replaces the tag list.
     *
     * Allowed after publication, unlike a rewrite: tags are discovery metadata, not
     * part of the brief a run was scored against. The caller validates and dedupes.
     */
    public void replaceTags(String tagsJson) {
        this.tags = tagsJson == null ? "[]" : tagsJson;
    }

    @PrePersist
    void onInsert() {
        Instant now = Instant.now();
        if (createdAt == null) {
            createdAt = now;
        }
        updatedAt = now;
    }

    @PreUpdate
    void onUpdate() {
        updatedAt = Instant.now();
    }
}
