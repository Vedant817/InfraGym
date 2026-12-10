package com.archforge.design.problems;

import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Random;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/** The streak rules, checked against a brute-force count over generated day sets. */
class StreakCalculatorTest {

    private static final LocalDate TODAY = LocalDate.of(2026, 12, 10);

    @Test
    void generatedDaysMatchABruteForceCount() {
        Random random = new Random(17);
        for (int trial = 0; trial < 200; trial++) {
            Set<LocalDate> days = new HashSet<>();
            int size = random.nextInt(40);
            for (int i = 0; i < size; i++) {
                days.add(TODAY.plusDays(random.nextInt(90) - 60L));
            }

            StreakCalculator.Streak streak = StreakCalculator.of(days, TODAY);

            // Brute force: longest run over the whole window, current run back from
            // today (or yesterday), distinct days.
            int longest = 0;
            int run = 0;
            for (long offset = -60; offset <= 90; offset++) {
                if (days.contains(TODAY.plusDays(offset))) { run++; longest = Math.max(longest, run); }
                else run = 0;
            }
            int current = 0;
            LocalDate cursor = days.contains(TODAY) ? TODAY : TODAY.minusDays(1);
            while (days.contains(cursor)) { current++; cursor = cursor.minusDays(1); }

            assertThat(streak.longest()).as("longest, trial %d", trial).isEqualTo(longest);
            assertThat(streak.current()).as("current, trial %d", trial).isEqualTo(current);
            assertThat(streak.activeDays()).isEqualTo(days.size());
            assertThat(streak.current()).isLessThanOrEqualTo(streak.longest());
        }
    }

    @Test
    void aDayInProgressDoesNotBreakTheStreak() {
        List<LocalDate> days = new ArrayList<>(List.of(
                TODAY.minusDays(1), TODAY.minusDays(2), TODAY.minusDays(3)));

        assertThat(StreakCalculator.of(days, TODAY).current()).isEqualTo(3);
        assertThat(StreakCalculator.of(days, TODAY).longest()).isEqualTo(3);

        days.add(TODAY);
        assertThat(StreakCalculator.of(days, TODAY).current()).isEqualTo(4);
    }

    @Test
    void noDaysIsNoStreak() {
        assertThat(StreakCalculator.of(List.of(), TODAY))
                .isEqualTo(new StreakCalculator.Streak(0, 0, 0));
        assertThat(StreakCalculator.of(null, TODAY))
                .isEqualTo(new StreakCalculator.Streak(0, 0, 0));
    }
}
