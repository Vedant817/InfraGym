package com.archforge.design.service;

import com.archforge.contracts.lifecycle.ScenarioType;
import com.archforge.design.domain.LeaderboardEntryEntity;
import com.archforge.design.domain.ProblemDifficulty;
import com.archforge.design.domain.ProblemEntity;
import com.archforge.design.domain.ProblemResultEntity;
import com.archforge.design.domain.ProblemStatus;
import com.archforge.design.problems.ProblemScorer;
import com.archforge.design.problems.RubricCriterion;
import com.archforge.design.problems.RubricOutcome;
import com.archforge.design.repository.LeaderboardEntryRepository;
import com.archforge.design.repository.ProblemRepository;
import com.archforge.design.repository.ProblemResultRepository;
import com.archforge.design.repository.ProblemPostRepository;
import com.archforge.design.repository.SavedProblemRepository;
import com.archforge.design.repository.SubmissionRepository;
import com.archforge.design.web.ProblemDtos;
import com.archforge.design.web.ScenarioCatalog;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.PageRequest;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * The problem library: proposals, review, the catalog and the leaderboards.
 *
 * <p>Visibility is the rule this class exists to keep in one place. A published problem is
 * readable by any authenticated account; an unpublished one is readable only by its author
 * and by reviewers. Everything that reads a problem goes through {@link #requireVisible},
 * so a new endpoint cannot forget the check.
 *
 * <p>Review is a role check, not an ownership check: an administrator reviews other people's
 * proposals, and an author can never publish their own.
 */
@Slf4j
@Service
public class ProblemService {

    /** How many problems a catalog page returns when the caller does not say. */
    private static final int DEFAULT_LIMIT = 50;
    private static final int MAX_LIMIT = 200;

    private final ProblemRepository problems;
    private final ProblemResultRepository results;
    private final SavedProblemRepository saved;
    private final ProblemPostRepository posts;
    private final LeaderboardEntryRepository leaderboard;
    private final SubmissionRepository submissions;
    private final ObjectMapper objectMapper;

    public ProblemService(ProblemRepository problems, ProblemResultRepository results,
                          SavedProblemRepository saved, ProblemPostRepository posts,
                          LeaderboardEntryRepository leaderboard,
                          SubmissionRepository submissions, ObjectMapper objectMapper) {
        this.problems = problems;
        this.results = results;
        this.saved = saved;
        this.posts = posts;
        this.leaderboard = leaderboard;
        this.submissions = submissions;
        this.objectMapper = objectMapper;
    }

    // ------------------------------------------------------------------ authoring

    /** Field limits for a proposal. A statement is documentation; a megabyte of it is abuse. */
    static final int MAX_TITLE = 200;
    static final int MAX_SUMMARY = 500;
    static final int MAX_STATEMENT = 50_000;
    static final int MAX_TAGS = 20;
    static final int MAX_TAG_LENGTH = 40;
    static final int MAX_RUBRIC_CRITERIA = 50;
    static final int MAX_STARTER_TOPOLOGY_BYTES = 256 * 1024;

    @Transactional
    public ProblemEntity create(ProblemDtos.ProposalRequest request, String authorId) {
        if (request == null) {
            throw badRequest("A problem proposal is required");
        }
        validateProposal(request);
        String slug = uniqueSlug(slugCandidate(request));
        ProblemEntity problem = ProblemEntity.proposal(slug, request.title(), request.summary(),
                request.statement(), parseDifficulty(request.difficulty()),
                writeTags(request.tags()), scenario(request.scenario()),
                writeNullable(request.starterTopology()), writeRubric(request.rubric()),
                passingScore(request.passingScore()), timeLimit(request.timeLimitSeconds()),
                authorId, authorId);
        return problems.save(problem);
    }

    @Transactional
    public ProblemEntity update(UUID id, ProblemDtos.ProposalRequest request,
                                String userId, boolean admin) {
        ProblemEntity problem = problems.findByIdForUpdate(id).orElseThrow(ProblemService::notFound);
        requireAuthorOrAdmin(problem, userId, admin);
        validateProposal(request);
        String slug = request.slug() == null || request.slug().isBlank()
                ? problem.getSlug()
                : uniqueSlug(slugCandidate(request), problem.getId());
        try {
            problem.rewrite(slug, request.title(), request.summary(), request.statement(),
                    parseDifficulty(request.difficulty()),
                    writeTags(request.tags()), scenario(request.scenario()),
                    writeNullable(request.starterTopology()), writeRubric(request.rubric()),
                    passingScore(request.passingScore()), timeLimit(request.timeLimitSeconds()));
        } catch (IllegalStateException e) {
            // The row was locked, so this is a problem that was published between the
            // author opening the editor and saving: the edit is refused, not applied.
            throw conflict(e.getMessage());
        }
        return problems.save(problem);
    }

    @Transactional
    public ProblemEntity submitForReview(UUID id, String userId, boolean admin) {
        ProblemEntity problem = problems.findByIdForUpdate(id).orElseThrow(ProblemService::notFound);
        requireAuthorOrAdmin(problem, userId, admin);
        validateForReview(problem);
        try {
            problem.submitForReview();
        } catch (IllegalStateException e) {
            throw conflict(e.getMessage());
        }
        return problems.save(problem);
    }

    @Transactional
    public ProblemEntity review(UUID id, ProblemDtos.ReviewRequest request, String reviewer,
                                boolean admin) {
        if (!admin) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN,
                    "Only a reviewer can publish or reject a problem");
        }
        ProblemEntity problem = problems.findByIdForUpdate(id).orElseThrow(ProblemService::notFound);
        if (problem.authoredBy(reviewer)) {
            // A reviewer approving their own proposal is not a review. Another
            // administrator has to look at it.
            throw new ResponseStatusException(HttpStatus.FORBIDDEN,
                    "A problem cannot be reviewed by its own author");
        }
        String decision = request == null || request.decision() == null
                ? "" : request.decision().trim().toUpperCase(Locale.ROOT);
        String notes = request == null ? null : request.notes();
        try {
            switch (decision) {
                case "APPROVE", "PUBLISH" -> {
                    validateForReview(problem);
                    problem.publish(notes);
                }
                case "REJECT" -> problem.reject(notes == null || notes.isBlank()
                        ? "Sent back by a reviewer without notes." : notes);
                default -> throw badRequest("decision must be APPROVE or REJECT");
            }
        } catch (IllegalStateException e) {
            throw conflict(e.getMessage());
        }
        return problems.save(problem);
    }

    @Transactional
    public ProblemEntity archive(UUID id, String userId, boolean admin) {
        ProblemEntity problem = problems.findByIdForUpdate(id).orElseThrow(ProblemService::notFound);
        requireAuthorOrAdmin(problem, userId, admin);
        problem.archive();
        return problems.save(problem);
    }

    // ------------------------------------------------------------------ reading

    @Transactional(readOnly = true)
    public ProblemDtos.ProblemDetail get(String slugOrId, String userId, boolean admin) {
        ProblemEntity problem = findBySlugOrId(slugOrId);
        requireVisible(problem, userId, admin);
        long attempts = results.countByProblemId(problem.getId());
        long solved = results.countByProblemIdAndPassedTrue(problem.getId());
        Integer myBest = null;
        boolean mySolved = false;
        if (userId != null) {
            var entry = leaderboard.findById(
                    new LeaderboardEntryEntity.Key(problem.getId(), userId)).orElse(null);
            if (entry != null) {
                myBest = entry.getBestScore();
                mySolved = entry.getFirstSolvedAt() != null;
            }
        }
        return new ProblemDtos.ProblemDetail(problem.getId(), problem.getSlug(), problem.getTitle(),
                problem.getSummary(), problem.getStatement(), problem.getDifficulty().name(),
                readTags(problem.getTags()), problem.getScenario(), problem.getStatus().name(),
                problem.getAuthorId(), problem.getAuthorName(), readJson(problem.getStarterTopology()),
                readRubric(problem.getRubric()), problem.getPassingScore(),
                problem.getTimeLimitSeconds(), problem.getReviewNotes(), problem.getPublishedAt(),
                problem.getCreatedAt(), problem.getUpdatedAt(), attempts, solved, myBest, mySolved);
    }

    @Transactional(readOnly = true)
    public List<ProblemDtos.ProblemSummary> list(String q, String difficulty, String tag,
                                                 String status, boolean mine, String userId,
                                                 boolean admin, int limit) {
        ProblemDifficulty filter = ProblemDifficulty.from(difficulty);
        ProblemStatus statusFilter;
        if (mine) {
            statusFilter = status == null || status.isBlank() ? null : parseStatus(status);
        } else if (admin && status != null && !status.isBlank()) {
            statusFilter = parseStatus(status);
        } else {
            // The catalog is public only. Drafts and rejected proposals are reachable
            // through `mine` or through a reviewer's status filter, never by browsing.
            statusFilter = ProblemStatus.PUBLISHED;
        }
        String query = q == null || q.isBlank() ? null : q.trim();
        String like = query == null
                ? null : "%" + query.toLowerCase(Locale.ROOT) + "%";
        String tagPattern = tag == null || tag.isBlank()
                ? null : "%\"" + tag.trim().toLowerCase(Locale.ROOT) + "\"%";
        // The search is native, so every optional filter is sent as text: an empty string
        // is "no filter" and keeps a null parameter (whose type Postgres cannot infer)
        // out of the SQL. Enums travel as their stored names.
        List<ProblemEntity> found = problems.search(
                statusFilter == null ? "" : statusFilter.name(),
                mine && userId != null ? userId : "",
                filter == null ? "" : filter.name(),
                query == null ? "" : query,
                like == null ? "" : like,
                tagPattern == null ? "" : tagPattern,
                PageRequest.of(0, clamp(limit)));
        java.util.Map<UUID, long[]> counts = new java.util.HashMap<>();
        if (!found.isEmpty()) {
            for (Object[] row : results.countsByProblemIds(
                    found.stream().map(ProblemEntity::getId).toList())) {
                counts.put((UUID) row[0], new long[]{
                        ((Number) row[1]).longValue(),
                        row[2] == null ? 0 : ((Number) row[2]).longValue()});
            }
        }
        return found.stream()
                .map(problem -> {
                    long[] count = counts.getOrDefault(problem.getId(), new long[]{0, 0});
                    return summary(problem, count[0], count[1]);
                })
                .toList();
    }

    @Transactional(readOnly = true)
    public ProblemDtos.CatalogStats stats() {
        return new ProblemDtos.CatalogStats(problems.countByStatus(ProblemStatus.PUBLISHED),
                problems.countByStatus(ProblemStatus.IN_REVIEW),
                problems.countByStatus(ProblemStatus.DRAFT));
    }

    @Transactional(readOnly = true)
    public List<ProblemDtos.LeaderboardRow> leaderboard(String slugOrId, int limit) {
        ProblemEntity problem = findBySlugOrId(slugOrId);
        if (!problem.getStatus().isPublic()) {
            throw notFound();
        }
        List<LeaderboardEntryEntity> entries =
                leaderboard.findByProblemIdOrderByBestScoreDescUpdatedAtAsc(problem.getId(),
                        PageRequest.of(0, clamp(limit)));
        List<ProblemDtos.LeaderboardRow> rows = new ArrayList<>(entries.size());
        for (int i = 0; i < entries.size(); i++) {
            LeaderboardEntryEntity entry = entries.get(i);
            rows.add(new ProblemDtos.LeaderboardRow(i + 1, entry.getUserId(), entry.getBestScore(),
                    entry.getAttempts(), entry.getFirstSolvedAt(), entry.getUpdatedAt()));
        }
        return List.copyOf(rows);
    }

    @Transactional(readOnly = true)
    public List<ProblemDtos.GlobalRow> globalLeaderboard(int limit) {
        List<LeaderboardEntryRepository.GlobalRanking> ranking =
                leaderboard.globalRanking(PageRequest.of(0, clamp(limit)));
        List<ProblemDtos.GlobalRow> rows = new ArrayList<>(ranking.size());
        for (int i = 0; i < ranking.size(); i++) {
            var row = ranking.get(i);
            rows.add(new ProblemDtos.GlobalRow(i + 1, row.getUserId(), row.getTotalScore(),
                    row.getSolved(), row.getAttempted(), row.getAttempts()));
        }
        return List.copyOf(rows);
    }

    /**
     * The signed-in user's profile: standing per problem and their recent scored runs.
     *
     * Assembled from the leaderboard fold and the result table in a fixed number of
     * queries (one per list plus one problem lookup each), never one query per row.
     */
    @Transactional(readOnly = true)
    public ProblemDtos.ProfileView profile(String userId) {
        List<LeaderboardEntryEntity> entries =
                leaderboard.findByUserIdOrderByBestScoreDesc(userId);
        Map<UUID, ProblemEntity> byId = problems.findAllById(
                        entries.stream().map(LeaderboardEntryEntity::getProblemId).toList())
                .stream().collect(java.util.stream.Collectors.toMap(ProblemEntity::getId, p -> p));
        List<ProblemDtos.ProfileBest> best = entries.stream()
                .map(entry -> {
                    ProblemEntity problem = byId.get(entry.getProblemId());
                    return new ProblemDtos.ProfileBest(entry.getProblemId(),
                            problem == null ? null : problem.getSlug(),
                            problem == null ? null : problem.getTitle(),
                            problem == null ? null : problem.getDifficulty().name(),
                            entry.getBestScore(), entry.getAttempts(), entry.getFirstSolvedAt());
                })
                .toList();
        long solved = entries.stream().filter(entry -> entry.getFirstSolvedAt() != null).count();
        long totalScore = entries.stream().mapToLong(LeaderboardEntryEntity::getBestScore).sum();

        List<ProblemResultEntity> recent =
                results.findByUserIdOrderByCreatedAtDesc(userId, PageRequest.of(0, 10));
        Map<UUID, ProblemEntity> recentProblems = problems.findAllById(
                        recent.stream().map(ProblemResultEntity::getProblemId).distinct().toList())
                .stream().collect(java.util.stream.Collectors.toMap(ProblemEntity::getId, p -> p));
        List<ProblemDtos.ProfileRun> runs = recent.stream()
                .map(result -> {
                    ProblemEntity problem = recentProblems.get(result.getProblemId());
                    return new ProblemDtos.ProfileRun(result.getSubmissionId(),
                            result.getProblemId(),
                            problem == null ? null : problem.getSlug(),
                            problem == null ? null : problem.getTitle(),
                            result.getTotalScore(), result.isPassed(), result.getCreatedAt());
                })
                .toList();
        var activeDays = results.activeDays(userId).stream()
                .map(java.sql.Date::toLocalDate).sorted().toList();
        var streak = com.archforge.design.problems.StreakCalculator.of(activeDays,
                java.time.LocalDate.now(java.time.ZoneOffset.UTC));
        return new ProblemDtos.ProfileView(userId, solved, entries.size(), totalScore,
                results.countByUserId(userId), best, runs,
                streak.current(), streak.longest(), streak.activeDays(),
                activeDays.stream().map(java.time.LocalDate::toString).toList());
    }

    // ------------------------------------------------------------------ saved lists

    /** Saves a published problem for the caller. Saving twice is a no-op. */
    @Transactional
    public void saveProblem(String userId, UUID problemId) {
        problems.findById(problemId)
                .filter(problem -> problem.getStatus().isPublic())
                .orElseThrow(ProblemService::notFound);
        var key = new com.archforge.design.domain.SavedProblemEntity.Key(userId, problemId);
        if (saved.findById(key).isEmpty()) {
            saved.save(com.archforge.design.domain.SavedProblemEntity.of(userId, problemId));
        }
    }

    /** Removes a saved problem. Removing one that is not saved is a no-op. */
    @Transactional
    public void unsaveProblem(String userId, UUID problemId) {
        saved.deleteById(new com.archforge.design.domain.SavedProblemEntity.Key(userId, problemId));
    }

    /** The caller's saved problems, newest first. */
    @Transactional(readOnly = true)
    public List<ProblemDtos.ProblemSummary> savedProblems(String userId, int limit) {
        return saved.findByUserIdOrderBySavedAtDesc(userId, PageRequest.of(0, clamp(limit)))
                .stream()
                .map(entry -> problems.findById(entry.getProblemId()).orElse(null))
                .filter(java.util.Objects::nonNull)
                .map(this::summary)
                .toList();
    }

    // ------------------------------------------------------------------ community tags

    /**
     * Adds a community tag to a published problem and returns the whole list.
     *
     * Any signed-in user may tag: tags are how the next person finds the problem,
     * and a published problem's brief is frozen but its discovery metadata is not.
     * The row is locked so two people adding tags at once cannot lose one, and a
     * tag that is already there (in any casing) is a no-op rather than a duplicate.
     */
    @Transactional
    public List<String> addTag(UUID problemId, String tag) {
        ProblemEntity problem = problems.findByIdForUpdate(problemId)
                .filter(candidate -> candidate.getStatus().isPublic())
                .orElseThrow(ProblemService::notFound);
        String clean = tag == null ? "" : tag.trim().replaceAll("\s+", " ");
        if (clean.isEmpty() || clean.length() > 40) {
            throw badRequest("A tag is 1-40 characters");
        }
        if (!clean.matches("[A-Za-z0-9][A-Za-z0-9 _-]*")) {
            throw badRequest("Tags are letters, digits, spaces, '_' or '-'");
        }
        List<String> current = new ArrayList<>(readTags(problem.getTags()));
        if (current.stream().noneMatch(existing -> existing.equalsIgnoreCase(clean))) {
            if (current.size() >= MAX_TAGS) {
                throw badRequest("A problem has at most " + MAX_TAGS + " tags");
            }
            current.add(clean);
        }
        problem.replaceTags(writeTags(current));
        problems.save(problem);
        return current;
    }

    // ------------------------------------------------------------------ discussions

    /** Posts to a published problem's discussion. */
    @Transactional
    public ProblemDtos.PostView post(String userId, String authorName, UUID problemId, String body) {
        problems.findById(problemId)
                .filter(problem -> problem.getStatus().isPublic())
                .orElseThrow(ProblemService::notFound);
        if (body == null || body.isBlank()) {
            throw badRequest("A post needs a body");
        }
        if (body.length() > 10_000) {
            throw badRequest("A post is at most 10000 characters");
        }
        return toPostView(posts.save(com.archforge.design.domain.ProblemPostEntity.create(
                problemId, userId, authorName, body.trim())));
    }

    /** A published problem's discussion, newest first. */
    @Transactional(readOnly = true)
    public List<ProblemDtos.PostView> discussion(UUID problemId, int limit) {
        problems.findById(problemId)
                .filter(problem -> problem.getStatus().isPublic())
                .orElseThrow(ProblemService::notFound);
        return posts.findByProblemIdOrderByCreatedAtDesc(problemId, PageRequest.of(0, clamp(limit)))
                .stream().map(ProblemService::toPostView).toList();
    }

    private static ProblemDtos.PostView toPostView(
            com.archforge.design.domain.ProblemPostEntity post) {
        return new ProblemDtos.PostView(post.getId(), post.getAuthorId(), post.getAuthorName(),
                post.getBody(), post.getCreatedAt());
    }

    /** A scored run, owner-only. */
    @Transactional(readOnly = true)
    public Optional<ProblemDtos.ProblemResultView> resultForSubmission(UUID submissionId,
                                                                      String userId) {        var submission = submissions.findByIdAndUserId(submissionId, userId).orElse(null);
        if (submission == null) {
            return Optional.empty();
        }
        return results.findBySubmissionId(submissionId).map(ProblemService::toResultView);
    }

    /** The scored result of a submission, used when the run page is assembled. */
    @Transactional(readOnly = true)
    public Optional<ProblemDtos.ProblemResultView> resultFor(UUID submissionId) {
        return results.findBySubmissionId(submissionId).map(ProblemService::toResultView);
    }

    public static ProblemDtos.ProblemResultView toResultView(ProblemResultEntity result) {
        return new ProblemDtos.ProblemResultView(result.getSubmissionId(), result.getProblemId(),
                result.getTotalScore(), result.getMaxScore(), result.isPassed(),
                parseOutcomes(result.getRubricResults()), result.getCreatedAt());
    }

    private static List<RubricOutcome> parseOutcomes(String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        try {
            return OUTCOME_MAPPER.readValue(json, new TypeReference<List<RubricOutcome>>() { });
        } catch (Exception e) {
            return List.of(new RubricOutcome("unreadable", "Stored rubric results could not be read",
                    0, false, null, null, "Stored rubric results are not valid JSON: " + e.getMessage()));
        }
    }

    /** One reader for stored rubric JSON; the outcomes are plain records. */
    private static final ObjectMapper OUTCOME_MAPPER = new ObjectMapper();

    // ------------------------------------------------------------------ helpers

    private ProblemDtos.ProblemSummary summary(ProblemEntity problem) {
        return summary(problem, results.countByProblemId(problem.getId()),
                results.countByProblemIdAndPassedTrue(problem.getId()));
    }

    private ProblemDtos.ProblemSummary summary(ProblemEntity problem, long attempts, long solved) {
        return new ProblemDtos.ProblemSummary(problem.getId(), problem.getSlug(), problem.getTitle(),
                problem.getSummary(), problem.getDifficulty().name(), readTags(problem.getTags()),
                problem.getScenario(), problem.getStatus().name(), problem.getAuthorId(),
                problem.getAuthorName(), problem.getPublishedAt(), problem.getUpdatedAt(),
                attempts, solved);
    }

    private ProblemEntity findBySlugOrId(String slugOrId) {
        if (slugOrId == null || slugOrId.isBlank()) {
            throw notFound();
        }
        try {
            return problems.findById(UUID.fromString(slugOrId.trim())).orElseThrow(ProblemService::notFound);
        } catch (IllegalArgumentException notAUuid) {
            return problems.findBySlug(slugOrId.trim().toLowerCase(Locale.ROOT))
                    .orElseThrow(ProblemService::notFound);
        }
    }

    private static void requireVisible(ProblemEntity problem, String userId, boolean admin) {
        if (problem.getStatus().isPublic()) {
            return;
        }
        if (admin || problem.authoredBy(userId)) {
            return;
        }
        // Same answer as a missing id: a 403 would confirm the problem exists.
        throw notFound();
    }

    private static void requireAuthorOrAdmin(ProblemEntity problem, String userId, boolean admin) {
        if (admin || problem.authoredBy(userId)) {
            return;
        }
        throw notFound();
    }

    /**
     * Bounds a proposal before it is stored.
     *
     * Every field is user data and every one of them is rendered back to other users,
     * so none is allowed to be unbounded: one 50 MB statement would fill a page, a
     * leaderboard query, and the row every reader loads.
     */
    private void validateProposal(ProblemDtos.ProposalRequest request) {
        if (request == null) {
            throw badRequest("A problem proposal is required");
        }
        if (request.title() == null || request.title().isBlank()) {
            throw badRequest("A problem needs a title");
        }
        if (request.title().trim().length() > MAX_TITLE) {
            throw badRequest("Title is at most " + MAX_TITLE + " characters");
        }
        if (request.summary() != null && request.summary().length() > MAX_SUMMARY) {
            throw badRequest("Summary is at most " + MAX_SUMMARY + " characters");
        }
        if (request.statement() == null || request.statement().isBlank()) {
            throw badRequest("A problem needs a statement");
        }
        if (request.statement().length() > MAX_STATEMENT) {
            throw badRequest("Statement is at most " + MAX_STATEMENT + " characters");
        }
        if (request.tags() != null) {
            if (request.tags().size() > MAX_TAGS) {
                throw badRequest("At most " + MAX_TAGS + " tags");
            }
            for (String tag : request.tags()) {
                if (tag != null && tag.length() > MAX_TAG_LENGTH) {
                    throw badRequest("A tag is at most " + MAX_TAG_LENGTH + " characters");
                }
            }
        }
        if (request.rubric() != null && request.rubric().size() > MAX_RUBRIC_CRITERIA) {
            throw badRequest("At most " + MAX_RUBRIC_CRITERIA + " rubric criteria");
        }
        String starter = writeNullable(request.starterTopology());
        if (starter != null && starter.getBytes(java.nio.charset.StandardCharsets.UTF_8).length
                > MAX_STARTER_TOPOLOGY_BYTES) {
            throw badRequest("Starter topology is at most " + (MAX_STARTER_TOPOLOGY_BYTES / 1024) + " KB");
        }
    }

    private void validateForReview(ProblemEntity problem) {        if (problem.getRubric() == null) {
            throw badRequest("A problem needs a rubric before it can be reviewed");
        }
        List<RubricCriterion> criteria = RubricCriterion.parseList(problem.getRubric(), objectMapper);
        if (criteria.isEmpty()) {
            throw badRequest("A problem needs at least one rubric criterion before it can be reviewed");
        }
        for (RubricCriterion criterion : criteria) {
            if (criterion.kind() == RubricCriterion.Kind.METRIC
                    && !ProblemScorer.SUPPORTED_METRICS.contains(criterion.metric())) {
                throw badRequest("Criterion '" + criterion.key() + "' names unsupported metric '"
                        + criterion.metric() + "'. Supported: "
                        + String.join(", ", ProblemScorer.SUPPORTED_METRICS.stream().sorted().toList()));
            }
        }
        ScenarioCatalog.require(problem.getScenario());
    }

    private String slugCandidate(ProblemDtos.ProposalRequest request) {
        String fromRequest = ProblemEntity.slugify(request.slug());
        if (fromRequest.isBlank()) {
            fromRequest = ProblemEntity.slugify(request.title());
        }
        if (fromRequest.isBlank()) {
            throw badRequest("A problem needs a title or a slug");
        }
        return fromRequest;
    }

    /** Appends -2, -3, ... so a repeated title never collides with an existing problem. */
    private String uniqueSlug(String candidate) {
        return uniqueSlug(candidate, null);
    }

    private String uniqueSlug(String candidate, UUID self) {
        String slug = candidate;
        for (int suffix = 2; suffix < 1000; suffix++) {
            Optional<ProblemEntity> existing = problems.findBySlug(slug);
            if (existing.isEmpty() || existing.get().getId().equals(self)) {
                return slug;
            }
            slug = candidate + "-" + suffix;
        }
        throw badRequest("Could not find a free slug for '" + candidate + "'");
    }

    private static ProblemDifficulty parseDifficulty(String raw) {
        ProblemDifficulty difficulty = ProblemDifficulty.from(raw);
        return difficulty == null ? ProblemDifficulty.MEDIUM : difficulty;
    }

    private static ProblemStatus parseStatus(String raw) {
        try {
            return ProblemStatus.valueOf(raw.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            throw badRequest("Unknown status '" + raw + "'. Accepted: DRAFT, IN_REVIEW, "
                    + "PUBLISHED, REJECTED, ARCHIVED");
        }
    }

    private static String scenario(String raw) {
        ScenarioType scenario = ScenarioCatalog.require(raw);
        return scenario.getValue();
    }

    private static int passingScore(Integer raw) {
        if (raw == null) {
            return 70;
        }
        if (raw < 0 || raw > 100) {
            throw badRequest("passingScore must be between 0 and 100");
        }
        return raw;
    }

    private static int timeLimit(Integer raw) {
        return raw == null ? 0 : Math.max(0, raw);
    }

    private static int clamp(int limit) {
        return Math.max(1, Math.min(limit <= 0 ? DEFAULT_LIMIT : limit, MAX_LIMIT));
    }

    private String writeTags(List<String> tags) {
        Set<String> unique = new LinkedHashSet<>();
        if (tags != null) {
            for (String tag : tags) {
                if (tag != null && !tag.isBlank()) {
                    unique.add(tag.trim());
                }
            }
        }
        return write(List.copyOf(unique));
    }

    private List<String> readTags(String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        try {
            return objectMapper.readValue(json, new TypeReference<List<String>>() { });
        } catch (Exception e) {
            log.warn("Stored tags are not a JSON array of strings: {}", json);
            return List.of();
        }
    }

    private String writeRubric(List<RubricCriterion> rubric) {
        return write(RubricCriterion.validate(rubric));
    }

    private List<RubricCriterion> readRubric(String json) {
        try {
            return RubricCriterion.parseList(json, objectMapper);
        } catch (IllegalArgumentException e) {
            log.warn("Stored rubric is invalid: {}", e.getMessage());
            return List.of();
        }
    }

    private Object readJson(String json) {
        if (json == null || json.isBlank()) {
            return null;
        }
        try {
            return objectMapper.readValue(json, Object.class);
        } catch (Exception e) {
            return null;
        }
    }

    private String writeNullable(Object value) {
        return value == null ? null : write(value);
    }

    private String write(Object value) {
        try {
            return objectMapper.writeValueAsString(value);
        } catch (Exception e) {
            throw badRequest("Value could not be serialized as JSON: " + e.getMessage());
        }
    }

    private static ResponseStatusException badRequest(String reason) {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST, reason);
    }

    private static ResponseStatusException conflict(String reason) {
        return new ResponseStatusException(HttpStatus.CONFLICT, reason);
    }

    private static ResponseStatusException notFound() {
        return new ResponseStatusException(HttpStatus.NOT_FOUND, "No such problem");
    }
}
