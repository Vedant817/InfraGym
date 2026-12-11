package com.archforge.simulation.workload;

import com.archforge.contracts.lifecycle.ScenarioType;
import com.archforge.simulation.support.TestGraphs;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.data.Offset.offset;

/**
 * Phase lookup and interpolation over simulated time.
 *
 * <p>Phases are what make a scenario mean something: "a flash sale" is not "high
 * throughput", it is a short extreme burst followed by collapse, and the difference is
 * visible in the queue-depth trace. The previous generator produced one flat number per
 * scenario, which made the shape unrepresentable.
 */
class WorkloadProfileTest {

    private static WorkloadProfile twoRamps() {
        return new WorkloadProfile(List.of(
                new WorkloadProfile.Phase("baseline", 10, 1.0, 1.0, false),
                new WorkloadProfile.Phase("spike", 10, 5.0, 1.0, true)), 20);
    }

    @Test
    @DisplayName("a flat phase holds its rate for the whole phase")
    void flatPhaseHolds() {
        WorkloadProfile profile = twoRamps();

        assertThat(profile.multiplierAt(0)).isEqualTo(1.0);
        assertThat(profile.multiplierAt(5)).isEqualTo(1.0);
        assertThat(profile.multiplierAt(9.99)).isEqualTo(1.0);
    }

    @Test
    @DisplayName("a ramp interpolates linearly, so a burst has a leading edge")
    void rampInterpolates() {
        WorkloadProfile profile = twoRamps();

        // The spike runs from 1x at second 10 to 5x at second 20.
        assertThat(profile.multiplierAt(10)).isEqualTo(1.0);
        assertThat(profile.multiplierAt(12.5)).isEqualTo(2.0);
        assertThat(profile.multiplierAt(15)).isEqualTo(3.0);
        assertThat(profile.multiplierAt(17.5)).isEqualTo(4.0);
    }

    @Test
    @DisplayName("a ramp can also fall, for traffic collapse")
    void rampFalls() {
        // The collapse runs from second 10 to second 20, falling 1.0 -> 0.1.
        WorkloadProfile profile = new WorkloadProfile(List.of(
                new WorkloadProfile.Phase("baseline", 10, 1.0, 1.0, false),
                new WorkloadProfile.Phase("collapse", 10, 0.1, 1.0, true)), 20);

        assertThat(profile.multiplierAt(10)).isEqualTo(1.0);
        // Quarter of the way through a 10-second collapse: 1.0 + (0.1 - 1.0) * 0.25.
        assertThat(profile.multiplierAt(12.5)).isCloseTo(0.775, offset(1e-9));
        assertThat(profile.multiplierAt(15)).isCloseTo(0.55, offset(1e-9));
        assertThat(profile.multiplierAt(20)).isCloseTo(0.1, offset(1e-9));
    }

    @Test
    @DisplayName("the phase name identifies where a regression belongs")
    void phaseNamesTheWindow() {
        WorkloadProfile profile = twoRamps();

        assertThat(profile.phaseAt(0)).isEqualTo("baseline");
        assertThat(profile.phaseAt(9.9)).isEqualTo("baseline");
        assertThat(profile.phaseAt(10)).isEqualTo("spike");
        assertThat(profile.phaseAt(19.9)).isEqualTo("spike");
    }

    @Test
    @DisplayName("past the end of the profile the last rate is held")
    void holdsTheLastRate() {
        WorkloadProfile profile = twoRamps();

        // A run longer than its profile must not fall to zero: that reads as "the
        // design served nothing at the end of the run", which is a bug report nobody
        // can act on.
        assertThat(profile.multiplierAt(25)).isEqualTo(5.0);
        assertThat(profile.multiplierAt(1000)).isEqualTo(5.0);
        assertThat(profile.phaseAt(1000)).isEqualTo("spike");
    }

    @Test
    @DisplayName("offered load scales the profile's multiplier by the nominal rate")
    void offeredLoadScales() {
        WorkloadProfile profile = twoRamps();

        assertThat(profile.offeredRpsAt(100, 0)).isEqualTo(100);
        assertThat(profile.offeredRpsAt(100, 15)).isEqualTo(300);
        assertThat(profile.offeredRpsAt(10_000, 15)).isEqualTo(30_000);
    }

    @Test
    @DisplayName("a phase boundary is exclusive of the next phase")
    void boundariesDoNotOverlap() {
        WorkloadProfile profile = twoRamps();

        // Second 10 belongs to the spike, not the baseline. Overlapping windows would
        // make a spike's samples appear in both phases.
        assertThat(profile.phaseAt(10)).isEqualTo("spike");
        assertThat(profile.multiplierAt(10)).isEqualTo(1.0);
    }

    @Test
    @DisplayName("total duration is the sum of the phases")
    void totalDuration() {
        assertThat(twoRamps().totalDurationSeconds()).isEqualTo(20);
    }

    @Test
    @DisplayName("a negative elapsed time is treated as the start")
    void negativeTimeIsTheStart() {
        assertThat(twoRamps().multiplierAt(-5)).isEqualTo(1.0);
        assertThat(twoRamps().phaseAt(-5)).isEqualTo("baseline");
    }

    @Test
    @DisplayName("an empty profile is rejected rather than silently serving nothing")
    void emptyProfileRejected() {
        assertThatThrownBy(() -> new WorkloadProfile(List.of(), 60))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("at least one phase");
    }

    @Test
    @DisplayName("a null phase list is rejected, not treated as empty")
    void nullProfileRejected() {
        assertThatThrownBy(() -> new WorkloadProfile(null, 60))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("a zero or negative phase duration is rejected")
    void invalidPhaseDurationRejected() {
        assertThatThrownBy(() -> new WorkloadProfile.Phase("zero", 0, 1.0, 1.0, false))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("positive duration");
    }

    @Test
    @DisplayName("a negative start multiplier is rejected")
    void negativeStartMultiplierRejected() {
        assertThatThrownBy(() -> new WorkloadProfile.Phase("bad", 10, 1.0, -1.0, false))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("negative start multiplier");
    }

    @Test
    @DisplayName("a negative target multiplier is rejected")
    void negativeTargetMultiplierRejected() {
        assertThatThrownBy(() -> new WorkloadProfile.Phase("bad", 10, -1.0, 0.0, false))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("negative target multiplier");
    }

    /**
     * Regression test for the bug that made every reported number out by a factor of a
     * thousand. A profile level is a <em>multiplier</em> of the graph's capacity, not an
     * absolute rate; the shapes used to bake nominal in and {@code offeredRpsAt} then
     * multiplied by nominal again.
     */
    @Test
    @DisplayName("levels are multipliers of nominal, so they are not squared")
    void levelsAreMultipliersNotRates() {
        WorkloadProfile profile = new WorkloadProfile(List.of(
                new WorkloadProfile.Phase("steady", 10, 2.0, 2.0, false)), 10);

        assertThat(profile.offeredRpsAt(1000, 5)).isEqualTo(2000);
        assertThat(profile.peakMultiplier()).isEqualTo(2.0);
        assertThat(profile.peakRps(1000)).isEqualTo(2000);

        // Scaling the design scales the load proportionally, and nothing else.
        assertThat(profile.offeredRpsAt(10, 5)).isEqualTo(20);
        assertThat(profile.offeredRpsAt(50_000, 5)).isEqualTo(100_000);
    }

    @Test
    @DisplayName("the peak is the higher of a phase's two levels, so a ramp counts")
    void peakIsTheHigherLevel() {
        // A recovery phase starts at 10x and ends at 1x. Its peak is the 10x it came
        // from, so the scenario's headline is not understated.
        WorkloadProfile profile = new WorkloadProfile(List.of(
                new WorkloadProfile.Phase("spike", 10, 5.0, 1.0, true),
                new WorkloadProfile.Phase("recovery", 10, 1.0, 5.0, true)), 20);

        assertThat(profile.peakMultiplier()).isEqualTo(5.0);
    }

    @Test
    @DisplayName("phases are immutable once constructed")
    void phasesAreImmutable() {
        java.util.List<WorkloadProfile.Phase> mutable = new java.util.ArrayList<>();
        mutable.add(new WorkloadProfile.Phase("a", 10, 1.0, 1.0, false));
        WorkloadProfile profile = new WorkloadProfile(mutable, 10);

        mutable.add(new WorkloadProfile.Phase("b", 10, 1.0, 1.0, false));

        assertThat(profile.phases()).hasSize(1);
        assertThatThrownBy(() -> profile.phases().add(
                new WorkloadProfile.Phase("c", 1, 1.0, 1.0, false)))
                .isInstanceOf(UnsupportedOperationException.class);
    }

    // --- the scenario contract, over every declared profile --------------------

    /**
     * Durations the contract is checked at.
     *
     * <p>Ten seconds is shorter than most shapes' minimum length, so every
     * {@code Math.max(1, duration - n)} floor is exercised; sixty is the duration at
     * which every shape happens to span exactly the requested window; six hundred is
     * longer than the failure shapes (fixed at 60 s), so the run spends most of its
     * time past the end of the profile -- which is exactly the hold this suite wants
     * to see.
     */
    private static final long[] CONTRACT_DURATIONS = {10, 60, 600};

    /**
     * Tick lengths the arrivals identity is checked at.
     *
     * <p>One second is the engine's default ({@code default-tick-millis: 1000}); half
     * of it proves the identity is algebra, not a coincidence of the default. Both
     * divide every phase duration, which the left-sum derivation requires: a tick
     * that straddled a phase boundary would see two different linear pieces.
     */
    private static final double[] CONTRACT_TICKS = {1.0, 0.5};

    /**
     * Absolute tolerance for an arithmetic identity, in requests.
     *
     * <p>The identities below are exact algebra over doubles, so the only error is
     * accumulation: a 600-second profile sums up to 1 200 terms, and the measured
     * worst residual is ~3e-12 requests. 1e-6 leaves three orders of margin while
     * still being small enough that a wrong phase boundary -- a jump of at least
     * 0.1 x baseline = 10 requests on these fixtures -- fails loudly.
     */
    private static final double IDENTITY_TOLERANCE = 1e-6;

    /** Tolerance for a value the phase list declares exactly (no sampling involved). */
    private static final double EXACT_TOLERANCE = 1e-9;

    private final WorkloadGenerator generator = new WorkloadGenerator();

    private WorkloadProfile generate(ScenarioType scenario, long durationSeconds) {
        return generator.generate(TestGraphs.deepChain(), scenario, durationSeconds);
    }

    /**
     * Every scenario reaches the extreme it declares, in the direction it declares,
     * and never leaves the band that extreme implies.
     *
     * <p>{@link ScenarioType#getExtremeLoadMultiplier()} is the number the UI and the
     * evaluator quote, so a shape that never reaches it is a lie about the run, and
     * one that exceeds it is worse: the evaluator would attribute a regression to a
     * load the scenario never promised. "Extreme" is direction-dependent -- the peak
     * for a burst (5x, 10x, 3x), the trough for a collapse (0.1x) -- and a scenario
     * declared at 1.0 is neither, which is why that case is asserted as a peak of
     * exactly baseline rather than "peak or trough". A failure scenario may dip below
     * baseline while it warms up, but it must never claim more load than the baseline
     * it is testing.
     *
     * <p>Two tolerances, deliberately different. The phase-level extreme is exact
     * arithmetic over the declared levels ({@code peakMultiplier} is a max of
     * constants), so it is held to 1e-9. The extreme a run actually samples is not: a
     * ramp reaches its end value only at the instant the phase ends, and a run reads
     * the rate once per tick, so the last sample before the edge is up to one tick's
     * rise short. The sampled extreme is therefore held to the profile's own steepest
     * ramp per tick -- derived from the phases, not guessed.
     */
    @ParameterizedTest
    @EnumSource(ScenarioType.class)
    @DisplayName("every scenario reaches, and never overshoots, its declared extreme")
    void declaredExtremeIsTheContract(ScenarioType scenario) {
        double baselineRps = generator.nominalCapacity(TestGraphs.deepChain());
        double declared = scenario.getExtremeLoadMultiplier();
        // A collapse legitimately starts at baseline on its way down, so the bound is
        // the larger of the declared extreme and 1.0 -- never the trough alone.
        double ceiling = Math.max(declared, 1.0);

        for (long duration : CONTRACT_DURATIONS) {
            WorkloadProfile profile = generate(scenario, duration);

            double observed = declared < 1.0
                    ? profile.minimumMultiplier()
                    : profile.peakMultiplier();
            double observedRps = declared < 1.0
                    ? baselineRps * profile.minimumMultiplier()
                    : profile.peakRps(baselineRps);

            assertThat(observed)
                    .as("%s at %ss: declared extreme %s", scenario, duration, declared)
                    .isCloseTo(declared, offset(EXACT_TOLERANCE));
            assertThat(observedRps)
                    .as("%s at %ss: extreme in rps over a %s rps baseline",
                            scenario, duration, baselineRps)
                    .isCloseTo(declared * baselineRps, offset(EXACT_TOLERANCE));

            double steepestRampPerTick = profile.phases().stream()
                    .filter(WorkloadProfile.Phase::ramp)
                    .mapToDouble(phase -> Math.abs(phase.targetMultiplier()
                            - phase.startMultiplier()) / phase.durationSeconds())
                    .max().orElse(0.0) * CONTRACT_TICKS[0];

            double sampledExtreme = declared < 1.0 ? Double.MAX_VALUE : 0.0;
            for (double t = 0; t <= profile.totalDurationSeconds() + CONTRACT_TICKS[0];
                 t += CONTRACT_TICKS[0]) {
                double multiplier = profile.multiplierAt(t);
                assertThat(multiplier)
                        .as("%s at %ss: multiplier at %ss", scenario, duration, t)
                        .isBetween(0.0, ceiling + EXACT_TOLERANCE);
                sampledExtreme = declared < 1.0
                        ? Math.min(sampledExtreme, multiplier)
                        : Math.max(sampledExtreme, multiplier);
            }
            assertThat(Math.abs(sampledExtreme - declared))
                    .as("%s at %ss: sampled extreme %s vs declared %s (one ramp tick is %s)",
                            scenario, duration, sampledExtreme, declared, steepestRampPerTick)
                    .isLessThanOrEqualTo(steepestRampPerTick + EXACT_TOLERANCE);
        }
    }

    /**
     * The arrivals a profile offers integrate to the requests its phases declare.
     *
     * <p>This is the generator's cumulative identity: a phase contributes
     * {@code duration * target} when it holds, and {@code duration * (start + end) / 2}
     * when it ramps linearly -- the area of a trapezoid. The left side is computed
     * from the phase list, the right from {@link WorkloadProfile#multiplierAt}, so a
     * disagreement is a lookup bug (a wrong boundary, a ramp read backwards), not the
     * same formula checked against itself.
     *
     * <p><b>The naive identity does not hold, and that is the real semantics.</b> The
     * engine samples the rate at the start of each tick and multiplies by the tick
     * length ({@code DiscreteEventSimulator.totalOffered}). A left Riemann sum of a
     * ramp is short by exactly half a tick's rise, so
     * {@code leftSum = integral - tick/2 * sum(end - start) over ramps}. The test
     * asserts that exact correction at 1e-6 rather than bending a profile to make a
     * bare equality pass. The tick-average arrivals (the rate at the tick's midpoint,
     * which for a linear phase is its exact mean) do equal the integral at 1e-6.
     */
    @ParameterizedTest
    @EnumSource(ScenarioType.class)
    @DisplayName("per-tick arrivals integrate to the declared request count")
    void arrivalsIntegrateToTheDeclaredShape(ScenarioType scenario) {
        double baselineRps = generator.nominalCapacity(TestGraphs.deepChain());

        for (long duration : CONTRACT_DURATIONS) {
            WorkloadProfile profile = generate(scenario, duration);
            double integral = baselineRps * declaredRequestSeconds(profile);

            for (double tick : CONTRACT_TICKS) {
                assertThat(baselineRps * tickAverageSum(profile, tick))
                        .as("%s at %ss, %ss ticks: tick-average arrivals vs integral",
                                scenario, duration, tick)
                        .isCloseTo(integral, offset(IDENTITY_TOLERANCE));
                assertThat(baselineRps * leftEndpointSum(profile, tick))
                        .as("%s at %ss, %ss ticks: left sum should be the integral "
                                + "minus half a tick per ramp", scenario, duration, tick)
                        .isCloseTo(integral - baselineRps * leftRampShortfall(profile, tick),
                                offset(IDENTITY_TOLERANCE));
            }
        }
    }

    /** Area under the declared phases: trapezoids for ramps, rectangles for holds. */
    private static double declaredRequestSeconds(WorkloadProfile profile) {
        return profile.phases().stream()
                .mapToDouble(phase -> phase.durationSeconds() * (phase.ramp()
                        ? (phase.startMultiplier() + phase.targetMultiplier()) / 2
                        : phase.targetMultiplier()))
                .sum();
    }

    /** Multiplier-seconds sampled at each tick's midpoint (a linear phase's exact mean). */
    private static double tickAverageSum(WorkloadProfile profile, double tickSeconds) {
        long ticks = Math.round(profile.totalDurationSeconds() / tickSeconds);
        double sum = 0;
        for (long tick = 0; tick < ticks; tick++) {
            sum += profile.multiplierAt((tick + 0.5) * tickSeconds) * tickSeconds;
        }
        return sum;
    }

    /** Multiplier-seconds sampled at each tick's start, as the simulator accumulates them. */
    private static double leftEndpointSum(WorkloadProfile profile, double tickSeconds) {
        long ticks = Math.round(profile.totalDurationSeconds() / tickSeconds);
        double sum = 0;
        for (long tick = 0; tick < ticks; tick++) {
            sum += profile.multiplierAt(tick * tickSeconds) * tickSeconds;
        }
        return sum;
    }

    /**
     * The exact amount a left sum loses on ramps: half a tick per ramp, signed.
     *
     * <p>For a ramp from {@code s} to {@code e} over {@code n} ticks the sampled
     * values are {@code s + (e - s) * i / n} for {@code i = 0..n-1}, whose mean is
     * {@code (s + e) / 2 - (e - s) / (2n)}. Summed over phases, the deficit is
     * {@code tick/2 * sum(e - s)}. A downward ramp has a negative deficit -- the left
     * sum over-counts it -- which is why this is added back rather than assumed
     * positive.
     */
    private static double leftRampShortfall(WorkloadProfile profile, double tickSeconds) {
        return tickSeconds / 2 * profile.phases().stream()
                .filter(WorkloadProfile.Phase::ramp)
                .mapToDouble(phase -> phase.targetMultiplier() - phase.startMultiplier())
                .sum();
    }

    /**
     * A profile ends as it says it does: a trailing hold holds, and past the end the
     * last rate is held rather than falling to zero.
     *
     * <p>Two different claims. The plateau claim only applies where the shape
     * declares one (the last phase is flat) -- the traffic-drop and saturation shapes
     * end on a recovery ramp, and asserting a plateau there would assert a shape the
     * generator never promised. The past-the-end claim applies to every shape:
     * {@link WorkloadProfile#multiplierAt} documents that it holds the final rate,
     * because dropping to zero reads as "the design served nothing at the end of the
     * run". That matters most for the failure shapes, whose profile is 60 s no matter
     * how long the run is: a 600 s run is 540 s of hold, and if the hold were zero the
     * last 90% of the run would offer nothing.
     */
    @ParameterizedTest
    @EnumSource(ScenarioType.class)
    @DisplayName("a trailing plateau holds, and every profile holds its last rate past the end")
    void endOfProfileHolds(ScenarioType scenario) {
        for (long duration : CONTRACT_DURATIONS) {
            WorkloadProfile profile = generate(scenario, duration);
            WorkloadProfile.Phase last = profile.phases().get(profile.phases().size() - 1);
            long end = profile.totalDurationSeconds();

            assertThat(profile.multiplierAt(end)).isEqualTo(last.targetMultiplier());
            assertThat(profile.multiplierAt(end + CONTRACT_TICKS[0]))
                    .isEqualTo(last.targetMultiplier());
            assertThat(profile.multiplierAt(end + 10_000)).isEqualTo(last.targetMultiplier());
            assertThat(profile.phaseAt(end + 10_000)).isEqualTo(last.name());

            if (!last.ramp()) {
                long plateauStart = end - last.durationSeconds();
                assertThat(profile.multiplierAt(plateauStart + last.durationSeconds() / 2.0))
                        .as("%s at %ss: the trailing %s plateau", scenario, duration, last.name())
                        .isEqualTo(last.targetMultiplier());
            }
        }
    }

    /**
     * The profile is a pure function of the scenario and the duration.
     *
     * <p>There is no seed to vary: {@link WorkloadGenerator#generate} reads a graph
     * only for its nominal rate and draws nothing random, so the "same seed" property
     * is input determinism -- generating twice must produce an equal profile, phase
     * for phase. The graph is varied as well (a single service at 1 000 rps against
     * the deep chain at 100 rps) to pin the stronger claim the multiplier design
     * rests on: the shape cannot depend on the design's capacity, only on the rate it
     * is applied to. If it did, one scenario would mean different things for two
     * designs and the "same shape for 5 rps and 50 000 rps" contract would be false.
     */
    @ParameterizedTest
    @EnumSource(ScenarioType.class)
    @DisplayName("the same scenario and duration produce an identical profile")
    void sameInputsProduceTheSameProfile(ScenarioType scenario) {
        for (long duration : CONTRACT_DURATIONS) {
            WorkloadProfile first = generate(scenario, duration);

            assertThat(generate(scenario, duration)).isEqualTo(first);
            assertThat(generator.generate(TestGraphs.singleNode(), scenario, duration).phases())
                    .isEqualTo(first.phases());
        }
    }
}
