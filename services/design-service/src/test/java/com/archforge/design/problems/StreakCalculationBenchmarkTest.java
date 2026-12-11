package com.archforge.design.problems;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collection;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Random;
import java.util.TreeSet;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The streak rules over ten thousand generated day sets, against a brute-force calendar.
 *
 * <p>{@link StreakCalculator} is pure and small, which is exactly why it is worth pinning
 * with a reference instead of examples: its three answers (current, longest, distinct
 * active days) are easy to get right on a neat input and easy to get wrong at the edges
 * an operator actually produces -- a day still in progress, a duplicate run on one day, a
 * day in the future from a clock skew, the turn of the year, a leap day. The existing
 * {@code StreakCalculatorTest} checks 200 random sets against a brute force; this is the
 * entry's full corpus, ten thousand sets across nine shapes, with the mismatch counted
 * per shape so a failure names the family that broke it.
 *
 * <p>The reference below is deliberately the slowest honest reading of the rules: walk
 * the calendar day by day over the whole span and count runs. The production code sorts
 * and compares gaps, so the two agree only if both are right -- a shared shortcut would
 * have to be made twice, independently, to hide.
 *
 * <p>The timezone half is not a numbers test. The calculator takes {@link LocalDate}, so
 * it can never see a zone; what a caller's zone decides is which calendar date a run
 * belongs to, and that mapping is the only place a 23- or 25-hour day could corrupt a
 * streak. The test derives the dates from instants in both UTC and Europe/Berlin around
 * each DST transition and asserts the same streak for the same evening runs -- so the
 * days are consecutive because they are calendar days, not because 86 400 seconds
 * elapsed.
 */
class StreakCalculationBenchmarkTest {

    /** A fixed "today" so the corpus is reproducible and boundary shapes can target it. */
    private static final LocalDate TODAY = LocalDate.of(2026, 12, 10);

    /** The entry's corpus size. */
    private static final int SETS = 10_000;

    /** Fixed seed: a failure reproduces the same set. */
    private static final long SEED = 20261211L;

    /**
     * The shapes the corpus rotates through.
     *
     * <p>Each one is a way a real profile's active days can look: nothing yet, only
     * yesterday or today, a wide scattered window, a solved run with duplicate days,
     * activity across New Year, a leap day, a dense window, a few days repeated many
     * times, and a set with null entries (the repository can hand back a null element;
     * the calculator documents that it ignores them).
     */
    private enum Shape {
        EMPTY, TODAY_EDGE, RANDOM_WINDOW, RUN_WITH_DUPLICATES, YEAR_BOUNDARY,
        LEAP_DAY, DENSE_WINDOW, DUPLICATE_HEAVY, WITH_NULLS;

        /** Draws one day list for this shape; nulls are allowed and are part of the test. */
        List<LocalDate> generate(Random random) {
            List<LocalDate> days = new ArrayList<>();
            switch (this) {
                case EMPTY -> {
                }
                case TODAY_EDGE -> {
                    int choice = random.nextInt(6);
                    if (choice >= 1) days.add(TODAY);
                    if (choice >= 2) days.add(TODAY.minusDays(1));
                    if (choice >= 3) days.add(TODAY.minusDays(2));
                    if (choice == 5) days.add(TODAY.plusDays(1));
                }
                case RANDOM_WINDOW -> {
                    int size = random.nextInt(31);
                    for (int i = 0; i < size; i++) {
                        days.add(TODAY.plusDays(random.nextInt(241) - 120L));
                    }
                }
                case RUN_WITH_DUPLICATES -> {
                    LocalDate start = TODAY.plusDays(random.nextInt(91) - 60L);
                    int length = 1 + random.nextInt(10);
                    for (int i = 0; i < length; i++) {
                        int repeats = 1 + random.nextInt(3);
                        for (int r = 0; r < repeats; r++) {
                            days.add(start.plusDays(i));
                        }
                    }
                }
                case YEAR_BOUNDARY -> {
                    LocalDate newYear = LocalDate.of(2025 + random.nextInt(2), 1, 1);
                    int size = random.nextInt(16);
                    for (int i = 0; i < size; i++) {
                        days.add(newYear.plusDays(random.nextInt(22) - 12L));
                    }
                }
                case LEAP_DAY -> {
                    // 2028 is a leap year: Feb 29 exists and must count as one calendar day.
                    LocalDate feb28 = LocalDate.of(2028, 2, 28);
                    int size = random.nextInt(5);
                    for (int i = 0; i < size; i++) {
                        days.add(feb28.plusDays(random.nextInt(4)));
                    }
                }
                case DENSE_WINDOW -> {
                    LocalDate end = TODAY.plusDays(random.nextInt(11) - 5L);
                    for (int offset = 39; offset >= 0; offset--) {
                        if (random.nextBoolean()) {
                            days.add(end.minusDays(offset));
                        }
                    }
                }
                case DUPLICATE_HEAVY -> {
                    for (int distinct = 0; distinct < 3; distinct++) {
                        LocalDate day = TODAY.minusDays(random.nextInt(5) + distinct);
                        int repeats = 5 + random.nextInt(16);
                        for (int r = 0; r < repeats; r++) {
                            days.add(day);
                        }
                    }
                }
                case WITH_NULLS -> {
                    int size = random.nextInt(6);
                    for (int i = 0; i < size; i++) {
                        days.add(TODAY.plusDays(random.nextInt(21) - 10L));
                    }
                    for (int nulls = random.nextInt(3) + 1; nulls > 0; nulls--) {
                        days.add(null);
                    }
                }
            }
            return days;
        }
    }

    /** The brute-force answer, computed by walking the calendar, not by sorting. */
    private record Reference(int current, int longest, int activeDays) {

        static Reference of(TreeSet<LocalDate> distinct, LocalDate today) {
            int longest = 0;
            int run = 0;
            if (!distinct.isEmpty()) {
                LocalDate first = distinct.first();
                LocalDate last = distinct.last();
                for (LocalDate day = first; !day.isAfter(last); day = day.plusDays(1)) {
                    if (distinct.contains(day)) {
                        run++;
                        longest = Math.max(longest, run);
                    } else {
                        run = 0;
                    }
                }
            }
            int current = 0;
            LocalDate cursor = distinct.contains(today) ? today : today.minusDays(1);
            while (distinct.contains(cursor)) {
                current++;
                cursor = cursor.minusDays(1);
            }
            return new Reference(current, longest, distinct.size());
        }
    }

    /** Per-shape counters, so the printed table and the failure both name the family. */
    private static final class Tally {
        private final Shape shape;
        private int sets;
        private long offered;
        private long distinct;
        private int currentMismatches;
        private int longestMismatches;
        private int activeMismatches;
        private int invariantViolations;

        private Tally(Shape shape) {
            this.shape = shape;
        }

        private String row() {
            return String.format("%-20s %5d %8d %8d %8d %8d %8d %8d",
                    shape, sets, offered, distinct, currentMismatches, longestMismatches,
                    activeMismatches, invariantViolations);
        }
    }

    @Test
    void tenThousandGeneratedDaySetsMatchABruteForceCalendarCount() {
        Random random = new Random(SEED);
        Map<Shape, Tally> tallies = new EnumMap<>(Shape.class);
        for (Shape shape : Shape.values()) {
            tallies.put(shape, new Tally(shape));
        }
        List<String> mismatches = new ArrayList<>();

        for (int trial = 0; trial < SETS; trial++) {
            Shape shape = Shape.values()[trial % Shape.values().length];
            List<LocalDate> days = shape.generate(random);
            Tally tally = tallies.get(shape);
            tally.sets++;
            tally.offered += days.size();

            TreeSet<LocalDate> distinct = days.stream()
                    .filter(Objects::nonNull)
                    .collect(Collectors.toCollection(TreeSet::new));
            tally.distinct += distinct.size();

            StreakCalculator.Streak streak = StreakCalculator.of(days, TODAY);
            Reference reference = Reference.of(distinct, TODAY);

            if (streak.current() != reference.current()) {
                tally.currentMismatches++;
                recordMismatch(mismatches, trial, shape, "current", streak.current(), reference.current());
            }
            if (streak.longest() != reference.longest()) {
                tally.longestMismatches++;
                recordMismatch(mismatches, trial, shape, "longest", streak.longest(), reference.longest());
            }
            if (streak.activeDays() != reference.activeDays()) {
                tally.activeMismatches++;
                recordMismatch(mismatches, trial, shape, "activeDays", streak.activeDays(), reference.activeDays());
            }
            // The answers must also make sense as a streak, whatever the input was.
            boolean consistent = streak.current() <= streak.longest()
                    && streak.longest() <= streak.activeDays()
                    && (streak.activeDays() == 0) == (streak.longest() == 0);
            if (!consistent) {
                tally.invariantViolations++;
                if (mismatches.size() < 20) {
                    mismatches.add(String.format(
                            "trial %d (%s): current/longest/activeDays = %d/%d/%d is not a streak",
                            trial, shape, streak.current(), streak.longest(), streak.activeDays()));
                }
            }
        }

        System.out.println("shape                  sets  offered distinct  curBad longBad actBad invBad");
        for (Shape shape : Shape.values()) {
            System.out.println(tallies.get(shape).row());
        }
        System.out.printf("total                   %d sets, %d offered entries, %d distinct days, "
                        + "%d mismatches%n",
                SETS,
                tallies.values().stream().mapToLong(tally -> tally.offered).sum(),
                tallies.values().stream().mapToLong(tally -> tally.distinct).sum(),
                mismatches.size());

        assertThat(mismatches).as("generated day sets that disagree with the calendar walk")
                .isEmpty();
    }

    private static void recordMismatch(List<String> mismatches, int trial, Shape shape,
                                       String field, int measured, int expected) {
        if (mismatches.size() < 20) {
            mismatches.add(String.format("trial %d (%s): %s was %d, calendar says %d",
                    trial, shape, field, measured, expected));
        }
    }

    /**
     * The today-vs-yesterday rule on both sides of a DST transition, in UTC and in the
     * zone that actually observes it.
     *
     * <p>A run is stored as a timestamp; the profile turns it into a calendar date in
     * some zone. On a 23- or 25-hour day that mapping is the only way a streak could
     * break, and the calculator -- which sees only dates -- must give the same answer
     * for the same evening runs whichever zone produced the dates. Both transitions are
     * checked: spring forward (2026-03-29, 23 hours) and fall back (2026-10-25, 25 hours).
     */
    @Test
    void theTodayOrYesterdayRuleHoldsAcrossDstInUtcAndTheZoneThatObservesIt() {
        ZoneId berlin = ZoneId.of("Europe/Berlin");

        for (LocalDate transition : List.of(LocalDate.of(2026, 3, 29), LocalDate.of(2026, 10, 25))) {
            Duration berlinDay = Duration.between(
                    transition.atStartOfDay(berlin), transition.plusDays(1).atStartOfDay(berlin));
            assertThat(berlinDay).as("length of %s in Berlin", transition)
                    .isIn(Duration.ofHours(23), Duration.ofHours(25));

            for (ZoneId zone : List.of(ZoneOffset.UTC, berlin)) {
                // One scored run each evening at 23:30 local, on the transition day and the
                // two before it. The instants are 23 or 25 hours apart across the change.
                List<Instant> runs = IntStream.rangeClosed(-2, 0)
                        .mapToObj(offset -> transition.plusDays(offset)
                                .atTime(23, 30).atZone(zone).toInstant())
                        .toList();
                List<LocalDate> days = runs.stream()
                        .map(run -> LocalDate.ofInstant(run, zone))
                        .toList();
                LocalDate today = days.get(days.size() - 1);

                StreakCalculator.Streak streak = StreakCalculator.of(days, today);
                assertThat(streak.current()).as("current on %s in %s", today, zone).isEqualTo(3);
                assertThat(streak.longest()).as("longest on %s in %s", today, zone).isEqualTo(3);
                assertThat(streak.activeDays()).isEqualTo(3);

                // Today still in progress: the same days count from yesterday.
                assertThat(StreakCalculator.of(days, today.plusDays(1)).current())
                        .as("yesterday rule after %s in %s", today, zone).isEqualTo(3);
                // A whole blank day breaks it.
                assertThat(StreakCalculator.of(days, today.plusDays(2)).current())
                        .as("gap after %s in %s", today, zone).isZero();
            }
        }
    }

    /**
     * Duplicate runs on one day count once, and a future day extends the longest run
     * without being counted as the current one -- the two rules the generated corpus
     * hits but that are worth reading as named cases.
     */
    @Test
    void duplicatesCountOnceAndAFutureDayIsNotCurrent() {
        Collection<LocalDate> days = List.of(
                TODAY.minusDays(1), TODAY.minusDays(1), TODAY.minusDays(2),
                TODAY.plusDays(1), TODAY.plusDays(2));

        StreakCalculator.Streak streak = StreakCalculator.of(days, TODAY);

        // Yesterday and the day before are the current run; today is blank, so it reads
        // from yesterday. The future days are a separate run of their own: they count
        // toward the longest (here a tie) but never toward the current one.
        assertThat(streak.current()).isEqualTo(2);
        assertThat(streak.longest()).isEqualTo(2);
        assertThat(streak.activeDays()).isEqualTo(4);
    }
}
