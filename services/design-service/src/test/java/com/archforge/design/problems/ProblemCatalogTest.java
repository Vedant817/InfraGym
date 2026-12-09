package com.archforge.design.problems;

import com.archforge.contracts.canvas.Topology;
import com.archforge.contracts.lifecycle.ScenarioType;
import com.archforge.design.domain.ProblemDifficulty;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;

import java.io.InputStream;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The built-in catalog is content, and content rots. This test runs the same validation the
 * seeder relies on: every entry parses, slugs are unique, the scenario exists, the starter
 * topology is a real topology, and every rubric metric is one the scorer understands.
 *
 * <p>Without it a typo in {@code catalog.json} would surface as a problem that silently never
 * seeds, or as one whose metric can never pass.
 */
class ProblemCatalogTest {

    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    void everyCatalogEntryIsSolvableAndWellFormed() throws Exception {
        List<ProblemCatalogSeeder.SeedProblem> catalog;
        try (InputStream in = new ClassPathResource("problems/catalog.json").getInputStream()) {
            catalog = mapper.readValue(in, new TypeReference<>() { });
        }

        assertThat(catalog).hasSizeGreaterThanOrEqualTo(8);

        Set<String> slugs = new HashSet<>();
        Set<ProblemDifficulty> difficulties = new HashSet<>();
        for (ProblemCatalogSeeder.SeedProblem seed : catalog) {
            assertThat(seed.slug()).as("slug").isNotBlank();
            assertThat(slugs.add(seed.slug())).as("duplicate slug %s", seed.slug()).isTrue();
            assertThat(seed.title()).as("title of %s", seed.slug()).isNotBlank();
            assertThat(seed.brief()).as("statement of %s", seed.slug()).isNotBlank();
            difficulties.add(ProblemDifficulty.from(seed.difficulty()));

            assertThat(seed.rubric()).as("rubric of %s", seed.slug()).isNotEmpty();
            RubricCriterion.validate(seed.rubric());
            for (RubricCriterion criterion : seed.rubric()) {
                if (criterion.kind() == RubricCriterion.Kind.METRIC) {
                    assertThat(ProblemScorer.SUPPORTED_METRICS)
                            .as("metric '%s' of %s", criterion.metric(), seed.slug())
                            .contains(criterion.metric());
                }
            }

            assertThat(seed.passingScore()).as("passing score of %s", seed.slug())
                    .isBetween(0, 100);

            // Throws on an unknown workload, which is what the seeder would hit.
            ScenarioType.fromValue(seed.scenario() == null ? "normal" : seed.scenario());

            if (seed.starterTopology() != null) {
                Topology topology = mapper.convertValue(seed.starterTopology(), Topology.class);
                assertThat(topology.nodeCount()).as("starter topology of %s", seed.slug())
                        .isGreaterThan(0);
            }
        }

        assertThat(difficulties).containsExactlyInAnyOrder(ProblemDifficulty.values());
    }
}
