package com.archforge.design.problems;

import com.archforge.design.domain.ProblemDifficulty;
import com.archforge.design.domain.ProblemEntity;
import com.archforge.design.repository.ProblemRepository;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.core.io.ClassPathResource;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.io.InputStream;
import java.util.List;
import java.util.Map;

/**
 * Installs the built-in problem catalog.
 *
 * <p>Idempotent by slug: a restart, a second instance, or a database that survived a
 * deployment finds its problems already there and writes nothing. The catalog lives in
 * {@code problems/catalog.json} rather than in SQL so a problem is edited as content --
 * statement, rubric, starter topology -- rather than as escaped literals in a migration.
 *
 * <p>Seeded problems are published through the same state machine as a user's proposal
 * (submit for review, then publish), so the catalog cannot contain a problem in a state the
 * product could not produce.
 */
@Slf4j
@Component
public class ProblemCatalogSeeder implements ApplicationRunner {

    private final ProblemRepository problems;
    private final ObjectMapper objectMapper;

    public ProblemCatalogSeeder(ProblemRepository problems, ObjectMapper objectMapper) {
        this.problems = problems;
        this.objectMapper = objectMapper;
    }

    @Override
    public void run(ApplicationArguments args) {
        seed();
    }

    /**
     * Loads the catalog, skipping anything already present.
     *
     * @return how many problems were created
     */
    @Transactional
    public int seed() {
        List<SeedProblem> catalog;
        try (InputStream in = new ClassPathResource("problems/catalog.json").getInputStream()) {
            catalog = objectMapper.readValue(in, new TypeReference<List<SeedProblem>>() { });
        } catch (Exception e) {
            // The catalog is part of the jar. If it cannot be read the build is wrong, but a
            // missing catalog must not stop a user from solving a contributed problem.
            log.error("Built-in problem catalog could not be read; continuing without it", e);
            return 0;
        }

        int created = 0;
        for (SeedProblem seed : catalog) {
            if (problems.existsBySlug(seed.slug())) {
                continue;
            }
            try {
                ProblemEntity problem = ProblemEntity.proposal(seed.slug(), seed.title(),
                        seed.summary(), seed.brief(),
                        ProblemDifficulty.from(seed.difficulty()),
                        write(seed.tags()), seed.scenario() == null ? "normal" : seed.scenario(),
                        seed.starterTopology() == null ? null : write(seed.starterTopology()),
                        write(seed.rubric()), seed.passingScore() == null ? 70 : seed.passingScore(),
                        seed.timeLimitSeconds() == null ? 0 : seed.timeLimitSeconds(),
                        ProblemEntity.SYSTEM_AUTHOR, "ArchForge");
                problem.submitForReview();
                problem.publish("Built-in catalog problem.");
                problems.save(problem);
                created++;
            } catch (DataIntegrityViolationException e) {
                // Another instance seeded the same slug between the check and the insert.
                log.info("Problem '{}' was seeded concurrently; keeping the existing row", seed.slug());
            }
        }
        if (created > 0) {
            log.info("Seeded {} built-in problem(s)", created);
        }
        return created;
    }

    private String write(Object value) {
        try {
            return objectMapper.writeValueAsString(value == null ? List.of() : value);
        } catch (Exception e) {
            throw new IllegalStateException("Catalog value could not be serialized", e);
        }
    }

    /** One entry of {@code catalog.json}. Unknown fields are ignored for forward compatibility. */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record SeedProblem(
            String slug,
            String title,
            String summary,
            String statement,
            String difficulty,
            List<String> tags,
            String scenario,
            @com.fasterxml.jackson.annotation.JsonProperty("starter_topology")
            Map<String, Object> starterTopology,
            List<RubricCriterion> rubric,
            @com.fasterxml.jackson.annotation.JsonProperty("passing_score")
            Integer passingScore,
            @com.fasterxml.jackson.annotation.JsonProperty("time_limit_seconds")
            Integer timeLimitSeconds,
            String description,
            @com.fasterxml.jackson.annotation.JsonProperty("functional_requirements")
            List<String> functionalRequirements,
            @com.fasterxml.jackson.annotation.JsonProperty("non_functional_requirements")
            List<String> nonFunctionalRequirements) {

        /**
         * The markdown brief.
         *
         * <p>Either written out as {@code statement}, or assembled from the structured
         * description and requirement lists so the catalog file stays readable instead of
         * being one escaped paragraph.
         */
        public String brief() {
            if (statement != null && !statement.isBlank()) {
                return statement;
            }
            StringBuilder text = new StringBuilder();
            if (description != null && !description.isBlank()) {
                text.append(description.trim()).append("\n\n");
            }
            appendSection(text, "Functional requirements", functionalRequirements);
            appendSection(text, "Non-functional requirements", nonFunctionalRequirements);
            return text.toString().trim();
        }

        private static void appendSection(StringBuilder text, String heading, List<String> items) {
            if (items == null || items.isEmpty()) {
                return;
            }
            text.append("## ").append(heading).append('\n');
            for (String item : items) {
                text.append("- ").append(item).append('\n');
            }
            text.append('\n');
        }
    }
}
