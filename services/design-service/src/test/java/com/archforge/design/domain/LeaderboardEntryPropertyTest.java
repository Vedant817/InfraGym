package com.archforge.design.domain;

import org.junit.jupiter.api.Test;

import java.util.Random;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The leaderboard fold's invariants, over generated score sequences.
 *
 * The fold is where a user's standing lives, and the failure that matters is silent:
 * a worse run overwriting a better one, or a redelivery not counting. One example
 * cannot catch that, so every trial applies a long random sequence and checks the
 * invariants after each step.
 */
class LeaderboardEntryPropertyTest {

    @Test
    void bestScoreNeverDecreasesAttemptsAlwaysIncreaseAndFirstSolveIsStable() {
        Random random = new Random(7);
        for (int trial = 0; trial < 30; trial++) {
            LeaderboardEntryEntity entry = LeaderboardEntryEntity.first(
                    UUID.randomUUID(), "solver", random.nextInt(101), UUID.randomUUID(),
                    random.nextBoolean());
            int best = entry.getBestScore();
            int attempts = entry.getAttempts();

            for (int step = 0; step < 100; step++) {
                int score = random.nextInt(101);
                boolean passed = random.nextBoolean();
                java.time.Instant solvedBefore = entry.getFirstSolvedAt();

                entry.record(score, UUID.randomUUID(), passed);

                attempts++;
                best = Math.max(best, score);
                assertThat(entry.getBestScore()).as("best score is monotonic").isEqualTo(best);
                assertThat(entry.getAttempts()).as("every recorded run counts").isEqualTo(attempts);
                if (solvedBefore != null) {
                    assertThat(entry.getFirstSolvedAt())
                            .as("the first solve time never moves").isEqualTo(solvedBefore);
                } else if (passed) {
                    assertThat(entry.getFirstSolvedAt()).as("a solve is recorded").isNotNull();
                }
            }
        }
    }
}
