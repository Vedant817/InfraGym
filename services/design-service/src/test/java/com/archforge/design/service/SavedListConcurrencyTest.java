package com.archforge.design.service;

import com.archforge.design.domain.ProblemDifficulty;
import com.archforge.design.domain.ProblemEntity;
import com.archforge.design.repository.ProblemRepository;
import com.archforge.design.repository.SavedProblemRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.data.domain.PageRequest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.testcontainers.containers.PostgreSQLContainer;

import java.sql.DriverManager;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Concurrent double-saves of one problem, through the real service and Postgres.
 *
 * <p>{@code saveProblem} used to be check-then-insert: read the key, insert when
 * absent. Two callers that read before either inserted both went on to insert,
 * and the primary key rejected the loser as a {@code DataIntegrityViolationException}
 * -- an HTTP 500 for a request that asked for exactly the idempotent result the
 * method documents. A mock cannot show that: the race lives in the gap between
 * the read and the commit. Eight callers released together on the same pair,
 * repeated over fresh users, is the counterexample; the assertion is not just
 * "one row" (the key guarantees that) but that every caller succeeds.
 *
 * <p>Postgres is the dependency because the conflict clause is Postgres's, and
 * the test creates its own schema and drops it, exactly like
 * {@code ProblemProgressPersistenceTest}; with {@code -Darchforge.test.postgres-url}
 * it reuses that server, otherwise it starts a throwaway container. Hibernate
 * builds the tables (Flyway off) for the same reason as
 * {@code CatalogSearchRelevanceTest}: on a shared server the pg_trgm extension
 * lives in {@code public}, which a migration-scoped search path cannot see, and
 * the migrations are not what is under test here. The test's own transaction is
 * disabled: each caller must commit its own insert for the race to be real.
 */
@DataJpaTest(properties = {"spring.jpa.hibernate.ddl-auto=create-drop",
        "spring.jpa.show-sql=false", "spring.flyway.enabled=false"})
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Import({ProblemService.class, SavedListConcurrencyTest.Beans.class})
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class SavedListConcurrencyTest {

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
            "saved_list_concurrency_test_" + UUID.randomUUID().toString().replace("-", "");

    private static final int RACERS = 8;
    private static final int ROUNDS = 10;

    @Autowired ProblemRepository problems;
    @Autowired SavedProblemRepository saved;
    @Autowired ProblemService service;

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
    }

    @AfterAll
    static void cleanup() throws Exception {
        if (url != null) {
            // Docker Desktop's Windows port proxy occasionally stalls a fresh
            // connection; the drop is idempotent, so retry instead of failing.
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

    @Test
    void concurrentDoubleSavesAllSucceedAndStoreOneRow() throws Exception {
        try (ExecutorService pool = Executors.newFixedThreadPool(RACERS)) {
            for (int round = 0; round < ROUNDS; round++) {
                ProblemEntity problem = ProblemEntity.proposal("race-" + UUID.randomUUID(), "Race",
                        null, "statement", ProblemDifficulty.EASY, "[]", "normal", null, "[]",
                        70, 0, "author", "Author");
                problem.submitForReview();
                problem.publish("ok");
                problems.saveAndFlush(problem);

                String racer = "racer-" + round + "-" + UUID.randomUUID();
                CyclicBarrier start = new CyclicBarrier(RACERS);
                List<Future<?>> runs = new ArrayList<>();
                for (int i = 0; i < RACERS; i++) {
                    runs.add(pool.submit(() -> {
                        start.await(30, TimeUnit.SECONDS);
                        service.saveProblem(racer, problem.getId());
                        return null;
                    }));
                }
                for (Future<?> run : runs) {
                    try {
                        run.get(30, TimeUnit.SECONDS);
                    } catch (ExecutionException e) {
                        throw new AssertionError(
                                "round " + round + ": a concurrent save failed", e.getCause());
                    }
                }

                assertThat(saved.findByUserIdOrderBySavedAtDesc(racer, PageRequest.of(0, 10)))
                        .as("round %d: one row per (user, problem)", round)
                        .hasSize(1);
            }
        }
    }
}
