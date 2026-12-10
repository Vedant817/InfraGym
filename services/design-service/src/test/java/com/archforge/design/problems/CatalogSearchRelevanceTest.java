package com.archforge.design.problems;

import com.archforge.design.repository.ProblemRepository;
import com.archforge.design.service.ProblemService;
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
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;

import java.sql.DriverManager;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * What the catalog search actually finds, measured against the real seeded catalog.
 *
 * <p>The fixture is hand-labelled from what a reader can see in the catalog -- title,
 * summary and tags -- not from what the query happens to return, so it can disagree with
 * it. That disagreement is the point: {@code q} now reads a stemmed index over
 * title/tags/summary as well as substrings, while a reader types the concept ("cache")
 * and expects every problem tagged {@code caching}. Precision alone cannot see a query
 * that returns too little (a subset scores 1.0), so each case also reports recall and
 * whether the returned set is exactly the expected one.
 *
 * <p>Runs against the running Postgres when the build passes
 * {@code -Darchforge.test.postgres-url=jdbc:postgresql://localhost:15432/archforge}; the
 * test then creates and drops its own schema, exactly like
 * {@code ProblemProgressPersistenceTest}. Without it, a throwaway container is used.
 */
// Hibernate builds the tables in the throwaway schema: the migrations are not what is
// under test, and V4's pg_trgm extension already lives in `public` on a shared server,
// where a migration-scoped search_path cannot see its operator class.
@DataJpaTest(properties = {"spring.jpa.hibernate.ddl-auto=create-drop",
        "spring.jpa.show-sql=false", "spring.flyway.enabled=false"})
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Import({ProblemService.class, CatalogSearchRelevanceTest.Beans.class})
class CatalogSearchRelevanceTest {

    /** The JPA slice has no Jackson auto-configuration; the repositories need one mapper. */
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
            "catalog_search_test_" + UUID.randomUUID().toString().replace("-", "");

    @Autowired ProblemRepository problems;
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

    /**
     * One labelled case.
     *
     * @param q          the free-text query, or null for a tag-only case
     * @param tag        the tag filter, or null for a text-only case
     * @param expected   slugs a reader would call relevant, from title/summary/tags
     * @param exactToday whether the current predicate is expected to answer it completely;
     *                   false marks a recorded gap (tag-only or stemmed match), and the
     *                   final assertion keeps that list honest
     */
    private record Case(String q, String tag, Set<String> expected, boolean exactToday) {
        static Case text(String q, boolean exactToday, String... expected) {
            return new Case(q, null, Set.of(expected), exactToday);
        }

        static Case tag(String tag, String... expected) {
            return new Case(null, tag, Set.of(expected), true);
        }

        String label() {
            return q != null ? "q=" + q : "tag=" + tag;
        }
    }

    private static final List<Case> CASES = List.of(
            // A reader searching "cache" means the concept, which is the caching tag.
            // Neither "cache" nor "caching" contains the other, so matching tag text
            // alone would not answer either -- the stemmed tsvector is what makes them
            // meet. Both are exact now, and both must stay that way.
            Case.text("cache", true, "url-shortener", "rate-limiter", "news-feed",
                    "ticketmaster", "distributed-cache"),
            Case.text("caching", true, "url-shortener", "rate-limiter", "news-feed",
                    "ticketmaster", "distributed-cache"),
            Case.text("queue", true, "ticketmaster"),
            Case.text("hashing", true, "url-shortener", "distributed-cache"),
            Case.text("latency", true, "url-shortener"),
            Case.text("distributed", true, "rate-limiter", "distributed-cache"),
            Case.text("payment", true, "payment-ledger"),
            Case.text("chat", true, "chat-service"),
            Case.text("video", true, "video-streaming"),
            Case.text("url", true, "url-shortener"),
            Case.tag("caching", "url-shortener", "rate-limiter", "news-feed", "ticketmaster",
                    "distributed-cache"),
            Case.tag("consistency", "ticketmaster", "payment-ledger"),
            Case.tag("hashing", "url-shortener", "distributed-cache"),
            Case.tag("cdn", "news-feed", "video-streaming"),
            Case.tag("queueing", "ticketmaster"),
            Case.tag("fan-out", "news-feed"));

    @Test
    void precisionAtTenOnTheSeededCatalog() {
        int created = new ProblemCatalogSeeder(problems, mapper).seed();
        assertThat(created).as("the built-in catalog seeds").isGreaterThanOrEqualTo(8);

        System.out.println("| case | returned | P@10 | R@10 | exact |");
        System.out.println("| --- | --- | --: | --: | :-- |");
        int exact = 0;
        int wrong = 0;
        for (Case c : CASES) {
            List<String> returned = problemService
                    .list(c.q(), null, c.tag(), null, false, null, false, 10)
                    .stream().map(ProblemDtos.ProblemSummary::slug).toList();
            Set<String> top = new LinkedHashSet<>(returned);
            int hits = (int) top.stream().filter(c.expected()::contains).count();
            // P@10 over the returned prefix: a short list is not padded with non-relevant
            // rows, so a complete tag filter can score 1.0 with only five catalog entries.
            double precision = top.isEmpty() ? 0.0 : hits / (double) Math.min(10, top.size());
            double recall = hits / (double) c.expected().size();
            boolean exactMatch = top.equals(c.expected());
            if (exactMatch) {
                exact++;
            } else {
                wrong++;
            }
            System.out.printf("| `%s` | %s | %.2f | %.2f | %s |%n", c.label(), top,
                    precision, recall, exactMatch ? "yes" : "no");

            // Whatever comes back must be relevant: precision is 1.0 on every non-empty list.
            assertThat(top).as("false positives for %s", c.label()).isSubsetOf(c.expected());
            if (c.exactToday()) {
                assertThat(top).as("complete result for %s", c.label()).isEqualTo(c.expected());
            }
        }

        long labelledGaps = CASES.stream().filter(c -> !c.exactToday()).count();
        assertThat(exact).as("cases answered exactly").isEqualTo(CASES.size() - (int) labelledGaps);
        // If a gap closes, this fails and the fixture (and docs/BENCHMARKS.md) must be
        // relabelled rather than silently passing with stale expectations.
        assertThat(wrong).as("recorded gaps").isEqualTo((int) labelledGaps);
    }
}
