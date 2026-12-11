package com.archforge.design.service;

import com.archforge.design.domain.ProblemDifficulty;
import com.archforge.design.domain.ProblemEntity;
import com.archforge.design.domain.ProblemStatus;
import com.archforge.design.problems.RubricCriterion;
import com.archforge.design.repository.ProblemRepository;
import com.archforge.design.web.ProblemDtos;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpStatus;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;
import org.testcontainers.containers.PostgreSQLContainer;

import java.sql.DriverManager;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The problem state machine and the row lock that makes it safe under a real race.
 *
 * <p>Invariant #13 -- a published problem cannot be rewritten by a stale draft save -- has two
 * halves. The status guard is the policy (only {@code DRAFT} and {@code REJECTED} are editable),
 * and the pessimistic row lock is what makes the guard see the <em>current</em> status instead of
 * the one the editor loaded minutes ago. Each half has its own failure mode: a missing guard
 * accepts a rewrite of a published brief, a missing lock lets the guard read a stale snapshot and
 * then write it back. So the matrix walks all 25 (status, action) pairs -- an action cannot be
 * legal by accident in a state nobody enumerated -- the soak races a save against
 * submit-and-publish through the real service, and the gated test holds the lock open to prove
 * the waiting save re-reads the committed status rather than its snapshot.
 *
 * <p>Postgres is the dependency because the lock is Postgres's: a mock cannot show that a second
 * transaction waits and then sees the newer row. The test creates its own schema and drops it,
 * exactly like {@code ProblemProgressPersistenceTest}; when the build passes
 * {@code -Darchforge.test.postgres-url=...} it reuses that server, otherwise it starts a
 * throwaway container.
 */
@DataJpaTest(properties = {"spring.jpa.hibernate.ddl-auto=validate", "spring.jpa.show-sql=false"})
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Import({ProblemService.class, ProblemStateMachineBenchmarkTest.Beans.class})
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class ProblemStateMachineBenchmarkTest {

    /** The JPA slice has no Jackson auto-configuration; the service needs one mapper. */
    @TestConfiguration
    static class Beans {
        @Bean
        ObjectMapper objectMapper() {
            return new ObjectMapper();
        }
    }

    private static PostgreSQLContainer<?> container;
    private static String url;
    private static String user;
    private static String password;
    private static final String SCHEMA =
            "problem_state_machine_test_" + UUID.randomUUID().toString().replace("-", "");

    private static final String AUTHOR = "author";
    private static final String REVIEWER = "reviewer";
    private static final String ORIGINAL_TITLE = "Title";
    private static final int ROUNDS = 40;

    @Autowired ProblemRepository problems;
    @Autowired ProblemService problemService;
    @Autowired PlatformTransactionManager transactionManager;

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
            // Docker Desktop's Windows port proxy occasionally stalls a fresh connection;
            // the schema drop is idempotent, so retry instead of failing a passing test.
            for (int attempt = 1; ; attempt++) {
                try (var connection = DriverManager.getConnection(url, user, password);
                     var statement = connection.createStatement()) {
                    statement.execute("DROP SCHEMA IF EXISTS " + SCHEMA + " CASCADE");
                    break;
                } catch (java.sql.SQLException e) {
                    if (attempt == 3) {
                        throw e;
                    }
                    Thread.sleep(1_000L * attempt);
                }
            }
        }
        if (container != null) {
            container.stop();
        }
    }

    // ------------------------------------------------------------------ the state machine

    /** The five mutators {@link ProblemEntity} exposes as lifecycle actions. */
    private enum Action { SUBMIT, PUBLISH, REJECT, ARCHIVE, REWRITE }

    private static ProblemEntity proposal() {
        return ProblemEntity.proposal("slug", ORIGINAL_TITLE, "summary", "statement",
                ProblemDifficulty.MEDIUM, "[]", "normal", null, "[]", 70, 0, AUTHOR, "Author");
    }

    /** An entity parked in {@code status} through the legal path, so the pair start is real. */
    private static ProblemEntity at(ProblemStatus status) {
        ProblemEntity problem = proposal();
        switch (status) {
            case DRAFT -> {
            }
            case IN_REVIEW -> problem.submitForReview();
            case PUBLISHED -> {
                problem.submitForReview();
                problem.publish("looks good");
            }
            case REJECTED -> {
                problem.submitForReview();
                problem.reject("needs a diagram");
            }
            case ARCHIVED -> problem.archive();
        }
        return problem;
    }

    private static void act(ProblemEntity problem, Action action) {
        switch (action) {
            case SUBMIT -> problem.submitForReview();
            case PUBLISH -> problem.publish("published");
            case REJECT -> problem.reject("rejected");
            case ARCHIVE -> problem.archive();
            case REWRITE -> problem.rewrite("slug", "Rewritten", "summary", "rewritten",
                    ProblemDifficulty.EASY, "[]", "normal", null, "[]", 60, 0);
        }
    }

    /**
     * The lifecycle as the product states it, written out here rather than asked from the
     * entity: a reference that called {@code isEditable()} would agree with the code even
     * when both were wrong.
     */
    private static boolean legal(ProblemStatus status, Action action) {
        return switch (action) {
            case SUBMIT -> status == ProblemStatus.DRAFT || status == ProblemStatus.REJECTED;
            case PUBLISH, REJECT -> status == ProblemStatus.IN_REVIEW;
            case ARCHIVE -> true;
            case REWRITE -> status == ProblemStatus.DRAFT || status == ProblemStatus.REJECTED;
        };
    }

    private static ProblemStatus after(ProblemStatus status, Action action) {
        return switch (action) {
            case SUBMIT -> ProblemStatus.IN_REVIEW;
            case PUBLISH -> ProblemStatus.PUBLISHED;
            case REJECT -> ProblemStatus.REJECTED;
            case ARCHIVE -> ProblemStatus.ARCHIVED;
            case REWRITE -> status;
        };
    }

    @Test
    void everyStatusActionPairIsLegalExactlyWhereTheLifecycleSays() {
        int legal = 0;
        int illegal = 0;
        for (ProblemStatus status : ProblemStatus.values()) {
            for (Action action : Action.values()) {
                ProblemEntity problem = at(status);
                String notesBefore = problem.getReviewNotes();
                var publishedBefore = problem.getPublishedAt();
                String label = action + " in " + status;
                if (legal(status, action)) {
                    legal++;
                    act(problem, action);
                    assertThat(problem.getStatus()).as(label).isEqualTo(after(status, action));
                    if (action == Action.REWRITE) {
                        assertThat(problem.getTitle()).as(label).isEqualTo("Rewritten");
                    } else {
                        assertThat(problem.getTitle()).as(label).isEqualTo(ORIGINAL_TITLE);
                    }
                    if (action == Action.SUBMIT) {
                        // A resubmission starts a fresh review; the old rejection notes would
                        // otherwise read as if they belonged to the new round.
                        assertThat(problem.getReviewNotes()).as(label).isNull();
                    }
                    if (action == Action.PUBLISH || action == Action.REJECT) {
                        assertThat(problem.getReviewNotes()).as(label)
                                .isEqualTo(action == Action.PUBLISH ? "published" : "rejected");
                    }
                    if (action == Action.PUBLISH) {
                        assertThat(problem.getPublishedAt()).as(label).isNotNull();
                    }
                } else {
                    illegal++;
                    assertThatThrownBy(() -> act(problem, action))
                            .as(label)
                            .isInstanceOf(IllegalStateException.class);
                    assertThat(problem.getStatus()).as(label + " leaves the status").isEqualTo(status);
                    assertThat(problem.getTitle()).as(label + " leaves the brief").isEqualTo(ORIGINAL_TITLE);
                    assertThat(problem.getReviewNotes()).as(label + " leaves the notes").isEqualTo(notesBefore);
                    assertThat(problem.getPublishedAt()).as(label + " leaves the timestamp")
                            .isEqualTo(publishedBefore);
                }
            }
        }
        // 5 statuses x 5 actions: archive is legal everywhere, submit/rewrite from two states,
        // publish/reject from one.
        assertThat(legal).isEqualTo(11);
        assertThat(illegal).isEqualTo(14);
        System.out.printf(java.util.Locale.ROOT,
                "state machine: %d pairs, %d legal, %d refused%n", legal + illegal, legal, illegal);
    }

    @Test
    void theStatusPredicatesAgreeWithTheLifecycle() {
        for (ProblemStatus status : ProblemStatus.values()) {
            assertThat(status.isPublic()).as(status.name())
                    .isEqualTo(status == ProblemStatus.PUBLISHED);
            assertThat(status.isEditable()).as(status.name())
                    .isEqualTo(status == ProblemStatus.DRAFT || status == ProblemStatus.REJECTED);
        }
    }

    // ------------------------------------------------------------------ the race

    /** What one save call returned: the title it tried to write and the failure, if any. */
    private record SaveOutcome(String title, RuntimeException failure) {
    }

    private ProblemDtos.ProposalRequest request(String title) {
        return new ProblemDtos.ProposalRequest(title, null, "summary", "statement", "EASY",
                List.of("concurrency"), "normal", null,
                List.of(new RubricCriterion("p99", "Fast", null, 100,
                        RubricCriterion.Kind.METRIC, "p99_latency_ms",
                        RubricCriterion.Operator.LTE, 100, null, false)),
                70, 0);
    }

    private SaveOutcome save(UUID id, String title) {
        try {
            problemService.update(id, request(title), AUTHOR, false);
            return new SaveOutcome(title, null);
        } catch (RuntimeException e) {
            return new SaveOutcome(title, e);
        }
    }

    private RuntimeException submitAndPublish(UUID id) {
        try {
            problemService.submitForReview(id, AUTHOR, false);
            problemService.review(id, new ProblemDtos.ReviewRequest("APPROVE", "ok"), REVIEWER, true);
            return null;
        } catch (RuntimeException e) {
            return e;
        }
    }

    /**
     * A stale editor save against the reviewer's submit-and-publish, on real transactions.
     *
     * <p>Both threads are released by one barrier, so the first lock acquisition is whatever the
     * scheduler decides -- sometimes the save, sometimes the review path -- and the assertion is
     * the same in both orders: once the reviewer has published, the stored row is still
     * {@code PUBLISHED} with the reviewer's title or the save's title, never a draft title with
     * the published status lost. Without the lock the save would read {@code DRAFT}, the publish
     * would commit, and Hibernate's full-column update would write {@code DRAFT} back over it;
     * that is exactly the lost publish this fails on.
     */
    @Test
    void aSaveRacingSubmitAndPublishNeverOverwritesThePublishedRow() throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(2);
        int accepted = 0;
        int refused = 0;
        try {
            for (int round = 0; round < ROUNDS; round++) {
                int attempt = round;
                UUID id = problemService.create(request("Round " + attempt), AUTHOR).getId();
                CyclicBarrier start = new CyclicBarrier(2);
                Future<SaveOutcome> saved = pool.submit(() -> {
                    start.await();
                    return save(id, "Stale save " + attempt);
                });
                Future<RuntimeException> published = pool.submit(() -> {
                    start.await();
                    return submitAndPublish(id);
                });
                SaveOutcome outcome = saved.get(60, TimeUnit.SECONDS);
                RuntimeException publishFailure = published.get(60, TimeUnit.SECONDS);

                assertThat(publishFailure).as("round %d: the reviewer's path", round).isNull();
                ProblemEntity stored = problems.findById(id).orElseThrow();
                assertThat(stored.getStatus()).as("round %d: the published status", round)
                        .isEqualTo(ProblemStatus.PUBLISHED);
                assertThat(stored.getPublishedAt()).as("round %d", round).isNotNull();
                if (outcome.failure() == null) {
                    accepted++;
                    // The save won the lock and committed before the review: its brief is the
                    // one that was published.
                    assertThat(stored.getTitle()).as("round %d", round).isEqualTo(outcome.title());
                } else {
                    refused++;
                    assertThat(outcome.failure()).as("round %d: refusal type", round)
                            .isInstanceOf(ResponseStatusException.class);
                    assertThat(((ResponseStatusException) outcome.failure()).getStatusCode())
                            .as("round %d: refusal status", round).isEqualTo(HttpStatus.CONFLICT);
                    assertThat(stored.getTitle()).as("round %d: a refused save left no trace", round)
                            .isEqualTo("Round " + attempt);
                }
            }
        } finally {
            pool.shutdownNow();
        }
        assertThat(accepted + refused).isEqualTo(ROUNDS);
        System.out.printf(java.util.Locale.ROOT,
                "publish-vs-save: %d rounds, %d saves accepted before publish, %d refused, "
                        + "0 stale overwrites%n", ROUNDS, accepted, refused);
    }

    /**
     * The lock itself, deterministically: one transaction holds the row after publishing it,
     * a save blocks, and when the lock is released the save must see {@code PUBLISHED} and
     * refuse with 409. A {@code findById} without the lock would have read the pre-publish
     * snapshot and written it back after the release, which is the stale overwrite invariant
     * #13 forbids -- so this test fails for that change even though the race test might not.
     */
    @Test
    void aSaveBlockedOnTheRowLockSeesThePublishedStatusWhenItUnblocks() throws Exception {
        UUID id = problemService.create(request("Lock proof"), AUTHOR).getId();
        ExecutorService pool = Executors.newFixedThreadPool(2);
        TransactionTemplate transaction = new TransactionTemplate(transactionManager);
        CyclicBarrier locked = new CyclicBarrier(2);
        CyclicBarrier release = new CyclicBarrier(2);
        try {
            Future<?> publisher = pool.submit(() -> transaction.executeWithoutResult(status -> {
                ProblemEntity problem = problems.findByIdForUpdate(id).orElseThrow();
                problem.submitForReview();
                problem.publish("published while the editor was open");
                problems.saveAndFlush(problem);
                await(locked);
                await(release);
            }));
            locked.await(30, TimeUnit.SECONDS);

            Future<SaveOutcome> saved = pool.submit(() -> save(id, "Stale draft save"));
            // Give the save time to reach the lock. If it has not started yet the outcome is the
            // same (it will read the published row), so this is never a flaky wait in the other
            // direction: with the lock held the save cannot finish no matter how slow it is.
            Thread.sleep(250);
            boolean finishedWhileLocked = saved.isDone();

            release.await(30, TimeUnit.SECONDS);
            SaveOutcome outcome = saved.get(60, TimeUnit.SECONDS);
            publisher.get(60, TimeUnit.SECONDS);

            assertThat(finishedWhileLocked).as("the save committed while the lock was held").isFalse();
            assertThat(outcome.failure()).isInstanceOf(ResponseStatusException.class);
            assertThat(((ResponseStatusException) outcome.failure()).getStatusCode())
                    .isEqualTo(HttpStatus.CONFLICT);
            ProblemEntity stored = problems.findById(id).orElseThrow();
            assertThat(stored.getStatus()).isEqualTo(ProblemStatus.PUBLISHED);
            assertThat(stored.getTitle()).isEqualTo("Lock proof");
        } finally {
            pool.shutdownNow();
        }
    }

    private static void await(CyclicBarrier barrier) {
        try {
            barrier.await(30, TimeUnit.SECONDS);
        } catch (Exception e) {
            throw new IllegalStateException("barrier timed out", e);
        }
    }
}
