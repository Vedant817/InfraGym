package com.archforge.design.problems;

import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * Solved streaks from the days a user had a scored run.
 *
 * Pure on purpose: the profile endpoint supplies the days, this decides the
 * numbers, and every rule below is testable without a database.
 *
 * The current streak counts back from today, or from yesterday when today has
 * no activity yet -- a day still in progress must not read as a broken streak.
 * The longest streak is the longest consecutive run ever, and active days are
 * distinct calendar days, so two runs on one day count once.
 */
public final class StreakCalculator {

    /** {@code current} and {@code longest} in days, plus the distinct active days. */
    public record Streak(int current, int longest, int activeDays) {
    }

    private StreakCalculator() {
    }

    public static Streak of(Collection<LocalDate> days, LocalDate today) {
        if (days == null || today == null) {
            return new Streak(0, 0, 0);
        }
        List<LocalDate> sorted = days.stream()
                .filter(Objects::nonNull)
                .distinct()
                .sorted()
                .toList();
        if (sorted.isEmpty()) {
            return new Streak(0, 0, 0);
        }

        int longest = 1;
        int run = 1;
        for (int i = 1; i < sorted.size(); i++) {
            if (ChronoUnit.DAYS.between(sorted.get(i - 1), sorted.get(i)) == 1) {
                run++;
            } else {
                run = 1;
            }
            longest = Math.max(longest, run);
        }

        Set<LocalDate> active = new HashSet<>(sorted);
        LocalDate cursor = active.contains(today) ? today : today.minusDays(1);
        int current = 0;
        while (active.contains(cursor)) {
            current++;
            cursor = cursor.minusDays(1);
        }
        return new Streak(current, longest, sorted.size());
    }
}
