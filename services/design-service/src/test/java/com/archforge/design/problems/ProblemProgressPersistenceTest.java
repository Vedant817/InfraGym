package com.archforge.design.problems;

import com.archforge.design.domain.LeaderboardEntryEntity;
import com.archforge.design.domain.NodeMetric;
import com.archforge.design.domain.ProblemDifficulty;
import com.archforge.design.domain.ProblemEntity;
import com.archforge.design.domain.ProblemResultEntity;
import com.archforge.design.domain.SimulationEntity;
import com.archforge.design.domain.SubmissionEntity;
import com.archforge.design.repository.EvaluationRepository;
import com.archforge.design.repository.DesignRepository;
import com.archforge.design.repository.LeaderboardEntryRepository;
import com.archforge.design.repository.NodeMetricRepository;
import com.archforge.design.repository.ProblemRepository;
import com.archforge.design.repository.ProblemResultRepository;
import com.archforge.design.repository.SimulationRepository;
import com.archforge.design.repository.SubmissionRepository;
import com.archforge.design.service.ProblemService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;

import java.sql.DriverManager;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Scoring and the leaderboard fold against a real Postgres.
 *
 * <p>The V2 migration, the JSON rubric round trip and the leaderboard's composite key are
 * schema facts that a mock cannot prove. What is pinned here is the whole path: a scored
 * submission writes one result, folds the best score, and a redelivery changes nothing.
 */
@DataJpaTest(properties = {"spring.jpa.hibernate.ddl-auto=validate", "spring.jpa.show-sql=false"})
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Import({ProblemProgressService.class, ProblemScorer.class,
        NodeMetricRepository.class, EvaluationRepository.class, ProblemService.class,
        ProblemProgressPersistenceTest.Beans.class})
class ProblemProgressPersistenceTest {

    /** The JPA slice has no Jackson auto-configuration; the repositories need one mapper. */
    @org.springframework.boot.test.context.TestConfiguration
    static class Beans {
        @org.springframework.context.annotation.Bean
        ObjectMapper objectMapper() {
            return new ObjectMapper();
        }
    }

    private static PostgreSQLContainer<?> container;
    private static String url;
    private static String user;
    private static String password;
    private static final String SCHEMA =
            "problem_progress_test_" + UUID.randomUUID().toString().replace("-", "");

    @Autowired ProblemRepository problems;
    @Autowired SubmissionRepository submissions;
    @Autowired DesignRepository designs;
    @Autowired SimulationRepository simulations;
    @Autowired NodeMetricRepository metrics;
    @Autowired ProblemResultRepository results;
    @Autowired LeaderboardEntryRepository leaderboard;
    @Autowired ProblemProgressService progress;
    @Autowired ProblemService problemService;
    @Autowired ObjectMapper mapper;

    @DynamicPropertySource
    static void database(DynamicPropertyRegistry properties) throws Exception {
        url = System.getProperty("archforge.test.postgres-url");
        user = System.getProperty("archforge.test.postgres-user", "archforge");
        password = System.getProperty("archforge.test.postgres-password", "archforge");
        if (url == null) {
            container = new PostgreSQLContainer<>("postgres:16-alpine");
            container.start();
            url = container.getJdbcUrl();
            user = container.getUsername();
            password = container.getPassword();
        }
        try (var connection = DriverManager.getConnection(url, user, password);
             var statement = connection.createStatement()) {
            statement.execute("CREATE SCHEMA " + SCHEMA);
        }
        properties.add("spring.datasource.url",
                () -> url + (url.contains("?") ? "&" : "?") + "currentSchema=" + SCHEMA);
        properties.add("spring.datasource.username", () -> user);
        properties.add("spring.datasource.password", () -> password);
        properties.add("spring.flyway.schemas", () -> SCHEMA);
        properties.add("spring.flyway.default-schema", () -> SCHEMA);
    }

    @AfterAll
    static void cleanup() throws Exception {
        if (url != null) {
            try (var connection = DriverManager.getConnection(url, user, password);
                 var statement = connection.createStatement()) {
                statement.execute("DROP SCHEMA " + SCHEMA + " CASCADE");
            }
        }
        if (container != null) {
            container.stop();
        }
    }

    private ProblemEntity publishedProblem() {
        String rubric = """
                [
                  {"key":"cache","title":"Cache","weight":50,"kind":"COMPONENT","nodeType":"CACHE"},
                  {"key":"p99","title":"Fast","weight":50,"kind":"METRIC",
                   "metric":"p99_latency_ms","operator":"LTE","threshold":100}
                ]""";
        ProblemEntity problem = ProblemEntity.proposal("race-" + UUID.randomUUID(), "Race",
                "summary", "statement", ProblemDifficulty.EASY, "[]", "normal", null, rubric,
                60, 0, "archforge", "ArchForge");
        problem.submitForReview();
        problem.publish("ok");
        return problems.saveAndFlush(problem);
    }

    private SubmissionEntity submission(UUID problemId, String userId, double p99) {
        var design = designs.saveAndFlush(com.archforge.design.domain.DesignEntity.create(
                userId, "Design", null, "normal", 1, 0));
        SubmissionEntity submission = SubmissionEntity.create(UUID.randomUUID(), design.getId(),
                userId, "normal", null,
                "{\"nodes\":[{\"id\":\"cache\",\"type\":\"cache\"}],\"edges\":[]}",
                com.archforge.contracts.canvas.Topology.empty(), Instant.now(), null);
        submission.attachProblem(problemId);
        submissions.saveAndFlush(submission);

        SimulationEntity simulation = SimulationEntity.of(UUID.randomUUID(), submission.getId(), "normal");
        simulation.apply("completed", 10, 10, 1000, 1000, 1000, 0, 0, "[]", null,
                Instant.now(), Instant.now());
        simulations.saveAndFlush(simulation);
        submission.attachSimulation(simulation.getId());
        submissions.saveAndFlush(submission);

        metrics.upsertAll(List.of(new NodeMetric(simulation.getId(), "cache-1", "cache", 100,
                p99 / 2, p99 * 0.9, p99, p99, 0, 0, 500, 400, 20, 0.9, 0, false, null)));
        return submission;
    }

    @Test
    void aScoredRunWritesOneResultAndFoldsTheLeaderboard() {
        ProblemEntity problem = publishedProblem();
        SubmissionEntity submission = submission(problem.getId(), "solver", 50);

        ProblemResultEntity result = progress.record(submission).orElseThrow();

        assertThat(result.getTotalScore()).isEqualTo(100);
        assertThat(result.isPassed()).isTrue();
        assertThat(results.findBySubmissionId(submission.getId())).isPresent();

        var entry = leaderboard.findById(
                new LeaderboardEntryEntity.Key(problem.getId(), "solver")).orElseThrow();
        assertThat(entry.getBestScore()).isEqualTo(100);
        assertThat(entry.getAttempts()).isEqualTo(1);
        assertThat(entry.getFirstSolvedAt()).isNotNull();
    }

    @Test
    void aRedeliveredEvaluationDoesNotScoreTwice() {
        ProblemEntity problem = publishedProblem();
        SubmissionEntity submission = submission(problem.getId(), "solver", 50);

        progress.record(submission);
        assertThat(progress.record(submission)).isEmpty();

        var entry = leaderboard.findById(
                new LeaderboardEntryEntity.Key(problem.getId(), "solver")).orElseThrow();
        assertThat(entry.getAttempts()).isEqualTo(1);
        assertThat(results.count()).isEqualTo(1);
    }

    @Test
    void aWorseSecondRunKeepsTheBestScoreButCountsTheAttempt() {
        ProblemEntity problem = publishedProblem();
        progress.record(submission(problem.getId(), "solver", 50));
        progress.record(submission(problem.getId(), "solver", 500));

        var entry = leaderboard.findById(
                new LeaderboardEntryEntity.Key(problem.getId(), "solver")).orElseThrow();
        assertThat(entry.getBestScore()).isEqualTo(100);
        assertThat(entry.getAttempts()).isEqualTo(2);
    }

    @Test
    void aRunThatAnswersNoProblemIsNotScored() {
        var design = designs.saveAndFlush(com.archforge.design.domain.DesignEntity.create(
                "solver", "Design", null, "normal", 0, 0));
        SubmissionEntity freeForm = SubmissionEntity.create(UUID.randomUUID(), design.getId(),
                "solver", "normal", null, "{}",
                com.archforge.contracts.canvas.Topology.empty(), Instant.now(), null);
        submissions.saveAndFlush(freeForm);

        assertThat(progress.record(freeForm)).isEmpty();
        assertThat(results.count()).isZero();
    }

    @Test
    void theGlobalRankingFoldsBestScoresAcrossProblems() {
        ProblemEntity first = publishedProblem();
        ProblemEntity second = publishedProblem();
        progress.record(submission(first.getId(), "solver", 50));
        progress.record(submission(second.getId(), "solver", 50));
        progress.record(submission(first.getId(), "other", 500));

        var ranking = leaderboard.globalRanking(
                org.springframework.data.domain.PageRequest.of(0, 10));

        assertThat(ranking).extracting(
                LeaderboardEntryRepository.GlobalRanking::getUserId).containsExactly("solver", "other");
        assertThat(ranking.get(0).getTotalScore()).isEqualTo(200);
        assertThat(ranking.get(0).getSolved()).isEqualTo(2);
        assertThat(ranking.get(1).getSolved()).isEqualTo(0);
    }

    @Test
    void aProfileShowsBestScoresAttemptsAndRecentRuns() {
        ProblemEntity problem = publishedProblem();
        progress.record(submission(problem.getId(), "solver", 50));
        progress.record(submission(problem.getId(), "solver", 500));

        var profile = problemService.profile("solver");

        assertThat(profile.username()).isEqualTo("solver");
        assertThat(profile.solved()).isEqualTo(1);
        assertThat(profile.attempted()).isEqualTo(1);
        // The worse second run did not replace the best.
        assertThat(profile.best()).hasSize(1);
        assertThat(profile.best().get(0).bestScore()).isEqualTo(100);
        assertThat(profile.best().get(0).attempts()).isEqualTo(2);
        assertThat(profile.best().get(0).slug()).isEqualTo(problem.getSlug());
        assertThat(profile.best().get(0).title()).isEqualTo("Race");
        assertThat(profile.recentRuns()).hasSize(2);
        assertThat(profile.runs()).isEqualTo(2);

        var nobody = problemService.profile("ghost");
        assertThat(nobody.best()).isEmpty();
        assertThat(nobody.recentRuns()).isEmpty();
        assertThat(nobody.solved()).isZero();
    }

    @Test
    void theCatalogSeederIsIdempotent() {
        ProblemCatalogSeeder seeder = new ProblemCatalogSeeder(problems, mapper);

        int first = seeder.seed();
        int second = seeder.seed();

        assertThat(first).isGreaterThanOrEqualTo(8);
        assertThat(second).isZero();
        assertThat(problems.count()).isEqualTo(first);
    }

    /**
     * Invariant #8: the evaluation and the simulation summary arrive on separate topics,
     * so the evaluation can be consumed first. Scoring then would store a verdict computed
     * from no measurements, and the result's primary key would refuse the corrected one.
     */
    @Test
    void anEvaluationThatArrivesBeforeTheSummaryIsNotScored() {
        ProblemEntity problem = publishedProblem();
        var design = designs.saveAndFlush(com.archforge.design.domain.DesignEntity.create(
                "solver", "Design", null, "normal", 1, 0));
        SubmissionEntity submission = SubmissionEntity.create(UUID.randomUUID(), design.getId(),
                "solver", "normal", null,
                "{\"nodes\":[{\"id\":\"cache\",\"type\":\"cache\"}],\"edges\":[]}",
                com.archforge.contracts.canvas.Topology.empty(), Instant.now(), null);
        submission.attachProblem(problem.getId());
        submissions.saveAndFlush(submission);

        // The verdict arrives first: there is nothing measured to score yet.
        assertThat(progress.record(submission)).isEmpty();
        assertThat(results.findBySubmissionId(submission.getId())).isEmpty();

        // The summary then lands with the measurements; the same call now scores.
        SimulationEntity simulation = SimulationEntity.of(UUID.randomUUID(), submission.getId(), "normal");
        simulation.apply("completed", 10, 10, 1000, 1000, 1000, 0, 0, "[]", null,
                Instant.now(), Instant.now());
        simulations.saveAndFlush(simulation);
        submission.attachSimulation(simulation.getId());
        submissions.saveAndFlush(submission);
        metrics.upsertAll(List.of(new NodeMetric(simulation.getId(), "cache-1", "cache", 100,
                5, 9, 10, 12, 0, 0, 500, 400, 20, 0.9, 0, false, null)));

        assertThat(progress.record(submission)).isPresent();
    }
}
