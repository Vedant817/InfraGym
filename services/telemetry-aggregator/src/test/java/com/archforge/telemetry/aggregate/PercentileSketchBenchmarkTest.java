package com.archforge.telemetry.aggregate;

import com.archforge.contracts.stats.Distribution;
import com.archforge.telemetry.config.AggregatorProperties;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.function.ToDoubleFunction;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Exact nearest-rank percentiles against a DDSketch-style log-bucketed sketch.
 *
 * <h2>Why this exists</h2>
 * The research matrix ({@code docs/FEATURE_RESEARCH.md} 4.2) kept percentile computation at
 * EVALUATE: the aggregator retains exact samples (capped at
 * {@link SampleWindow#MAX_SAMPLES}) and sorts them, while HdrHistogram, DDSketch and
 * t-digest trade exactness for bounded memory. The criterion there is p99 relative error
 * under 1% <em>and</em> at least 5x less retained memory than the sample list. This test
 * measures both rather than arguing about them.
 *
 * <h2>What is measured</h2>
 * {@link #SAMPLES} values per distribution -- uniform, lognormal, bimodal and a heavy-tail
 * Pareto, the shapes latency actually takes -- with exact p50/p95/p99 from
 * {@link Distribution} (the production implementation, so the exact column is what the
 * product reports) against the sketch. Memory is charged as the matrix states it: 8 bytes
 * per retained sample, 16 bytes per non-empty bucket (8 for the value, 8 for the count).
 * Map overhead is ignored on the sketch side and boxing on the exact side, so the
 * comparison is not tilted toward either.
 *
 * <h2>The sketch</h2>
 * A value {@code v > 0} gets index {@code i = ceil(log(v)/log(gamma))}, so it lies in
 * {@code (gamma^(i-1), gamma^i]}: returning either endpoint is within {@code gamma-1}, the
 * bound the matrix names. The sketch returns the geometric midpoint
 * {@code gamma^(i-0.5)}, whose bound is the tighter {@code (gamma-1)/(gamma+1)} -- 0.50% at
 * {@code gamma = 1.01}. Quantiles use the same nearest-rank walk over sorted buckets that
 * {@link Distribution} uses over sorted samples, so the only difference between the two
 * columns is bucket resolution, not a different definition of "p99".
 *
 * <h2>What the benchmark found, and the decision</h2>
 * At a million samples the sketch wins overwhelmingly (see the printed table and
 * {@code docs/BENCHMARKS.md} 5): every distribution is inside the 1% p99 bound and the
 * memory ratio is 655-1157x. But the sketch's memory is set by the <em>value span</em>,
 * not the sample count -- roughly {@code 16 * 231 * decades} bytes at gamma=1.01, because
 * one decade is {@code ln(10)/ln(1.01)} = 231 buckets -- while exact memory is
 * {@code 8n}. The 5x criterion therefore needs thousands of samples, and production never
 * has them: the engine emits one sample per (node, metric, tick), a 10-tick window holds
 * 10 per series, and the whole-run roll-up is itself capped at
 * {@link SampleWindow#MAX_SAMPLES}. {@link #productionSampleCounts()} measures exactly
 * those counts: at a window the sketch is 2x <em>larger</em> (at most one bucket per
 * sample, but a bucket costs 16 bytes against a sample's 8), and even at the 2000-sample
 * cap the best ratio is 4.31x -- under 5x. Combined with the exactness contract (the
 * engine and the aggregator share {@link Distribution} so their p99s cannot disagree, and
 * the existing telemetry tests assert exact values), the decision is KEEP: the sketch is
 * the right tool at stream scale, and this windowed fold is not at stream scale.
 */
class PercentileSketchBenchmarkTest {

    /** Large enough that the sketch's asymptotic behaviour is the only thing left in the ratio. */
    private static final int SAMPLES = 1_000_000;

    /**
     * 1% per-bucket width.
     *
     * <p>Chosen from the matrix's error budget, not from the data: one decade is
     * {@code ln(10)/ln(1.01)} = 231 buckets, which is the memory cost this test then holds
     * the criterion against.
     */
    private static final double GAMMA = 1.01;

    /** Fixed seeds: a benchmark that moves between runs decides nothing. */
    private static final long SEED = 42L;

    /** Four shapes latency takes, each a sampler over a seeded {@link Random}. */
    private static final List<Shape> SHAPES = List.of(
            new Shape("uniform", random -> 10 + random.nextDouble() * 990),
            new Shape("lognormal", random -> Math.exp(Math.log(40) + 0.9 * random.nextGaussian())),
            new Shape("bimodal", random -> random.nextDouble() < 0.8
                    ? Math.exp(Math.log(20) + 0.2 * random.nextGaussian())
                    : Math.exp(Math.log(400) + 0.3 * random.nextGaussian())),
            // alpha = 1.5: finite mean, infinite variance, so the tail is genuinely heavy
            // rather than a lognormal wearing a Pareto label. 1-u is (0,1], never zero.
            new Shape("pareto(1.5)", random -> 5 / Math.pow(1 - random.nextDouble(), 1 / 1.5)));

    private record Shape(String name, ToDoubleFunction<Random> sampler) {
    }

    @Test
    @DisplayName("at 1M samples: p99 error under 1% and at least 5x less memory, on every distribution")
    void millionSamples() {
        System.out.printf(Locale.ROOT,
                "%n 1 000 000 samples per distribution, gamma=%.2f "
                        + "(bucket bound %.2f%%, midpoint bound %.2f%%)%n",
                GAMMA, (GAMMA - 1) * 100, (GAMMA - 1) / (GAMMA + 1) * 100);
        System.out.printf(Locale.ROOT,
                " %-12s %10s %10s %7s %10s %10s %7s %10s %10s %7s %8s %10s %10s %8s%n",
                "distribution", "p50 exact", "p50 sketch", "err", "p95 exact", "p95 sketch",
                "err", "p99 exact", "p99 sketch", "err", "buckets", "exact MiB",
                "sketch KiB", "ratio");

        for (Shape shape : SHAPES) {
            double[] samples = generate(shape, SAMPLES);
            Distribution exact = Distribution.of(samples);

            LogBucketSketch sketch = new LogBucketSketch(GAMMA);
            for (double sample : samples) {
                sketch.add(sample);
            }

            double p50Error = relativeError(exact.p50(), sketch.percentile(50));
            double p95Error = relativeError(exact.p95(), sketch.percentile(95));
            double p99Error = relativeError(exact.p99(), sketch.percentile(99));
            long exactBytes = (long) SAMPLES * 8;
            long sketchBytes = sketch.memoryBytes();
            double ratio = (double) exactBytes / sketchBytes;

            System.out.printf(Locale.ROOT,
                    " %-12s %10.3f %10.3f %6.2f%% %10.3f %10.3f %6.2f%% %10.3f %10.3f "
                            + "%6.2f%% %8d %10.1f %10.1f %7.0fx%n",
                    shape.name(),
                    exact.p50(), sketch.percentile(50), p50Error * 100,
                    exact.p95(), sketch.percentile(95), p95Error * 100,
                    exact.p99(), sketch.percentile(99), p99Error * 100,
                    sketch.bucketCount(), exactBytes / 1024.0 / 1024.0,
                    sketchBytes / 1024.0, ratio);

            assertThat(p50Error)
                    .as("%s: p50 within the sketch's guarantee", shape.name())
                    .isLessThan(0.01);
            assertThat(p95Error)
                    .as("%s: p95 within the sketch's guarantee", shape.name())
                    .isLessThan(0.01);
            assertThat(p99Error)
                    .as("%s: the matrix's p99 criterion", shape.name())
                    .isLessThan(0.01);
            assertThat(ratio)
                    .as("%s: the matrix's 5x memory criterion", shape.name())
                    .isGreaterThanOrEqualTo(5.0);
        }
    }

    @Test
    @DisplayName("at production sample counts the sketch never reaches 5x -- at a window it is larger")
    void productionSampleCounts() {
        // The two counts production actually computes a percentile over:
        //  - one window of one series: windowSizeTicks ticks, one sample per tick;
        //  - the whole-run roll-up, which SampleWindow.mergeInto caps at MAX_SAMPLES.
        int perWindow = (int) new AggregatorProperties().getWindowSizeTicks();
        int rollupCap = SampleWindow.MAX_SAMPLES;

        System.out.printf(Locale.ROOT,
                "%n production sample counts (exact bytes vs sketch bytes, gamma=%.2f)%n",
                GAMMA);
        System.out.printf(Locale.ROOT,
                " %-12s %10s %10s %10s %8s %10s%n",
                "distribution", "n", "exact B", "buckets", "sketch B", "ratio");

        List<Double> windowRatios = new ArrayList<>();
        List<Double> rollupRatios = new ArrayList<>();
        for (Shape shape : SHAPES) {
            for (int n : new int[] {perWindow, rollupCap}) {
                double[] samples = generate(shape, n);
                LogBucketSketch sketch = new LogBucketSketch(GAMMA);
                for (double sample : samples) {
                    sketch.add(sample);
                }
                long exactBytes = (long) n * 8;
                long sketchBytes = sketch.memoryBytes();
                double ratio = (double) exactBytes / sketchBytes;

                System.out.printf(Locale.ROOT,
                        " %-12s %10d %10d %10d %8d %8.2fx%n",
                        shape.name(), n, exactBytes, sketch.bucketCount(), sketchBytes, ratio);

                (n == perWindow ? windowRatios : rollupRatios).add(ratio);
            }
        }

        // A window is where the sketch loses: at most one bucket per sample, but each
        // bucket is charged 16 bytes against a sample's 8, so it is strictly larger.
        assertThat(windowRatios)
                .as("at one window per series the sketch is larger than the samples")
                .allMatch(ratio -> ratio < 1.0);
        // At the retention cap it saves memory, but never reaches the matrix's 5x.
        assertThat(rollupRatios)
                .as("even at the 2000-sample cap no distribution reaches 5x")
                .allMatch(ratio -> ratio < 5.0);
    }

    // ------------------------------------------------------------- the samples

    private static double[] generate(Shape shape, int n) {
        Random random = new Random(SEED + shape.name().hashCode());
        double[] samples = new double[n];
        for (int i = 0; i < n; i++) {
            samples[i] = shape.sampler().applyAsDouble(random);
        }
        return samples;
    }

    /** {@code (sketch - exact) / exact}: positive means the sketch over-estimated. */
    private static double relativeError(double exact, double sketch) {
        return exact == 0 ? 0 : (sketch - exact) / exact;
    }

    // -------------------------------------------------------------- the sketch

    /**
     * A minimal DDSketch: index -> count, quantile by cumulative nearest rank.
     *
     * <p>A {@code HashMap} and a sort on read, not the paper's compact array: this test
     * measures the memory the matrix charges (buckets x 16 bytes), so the container's own
     * overhead is irrelevant and the faster map keeps a million inserts per distribution
     * cheap. Zero and negative values get their own count because {@code log} has no
     * bucket for them; latency is positive, so it stays empty here.
     */
    private static final class LogBucketSketch {

        private final double gamma;
        private final double logGamma;
        private final Map<Long, Long> buckets = new HashMap<>();
        private long zeroes;
        private long count;

        LogBucketSketch(double gamma) {
            this.gamma = gamma;
            this.logGamma = Math.log(gamma);
        }

        void add(double value) {
            count++;
            if (value <= 0) {
                zeroes++;
                return;
            }
            buckets.merge((long) Math.ceil(Math.log(value) / logGamma), 1L, Long::sum);
        }

        /**
         * Nearest-rank quantile, the same rank formula as {@link Distribution#percentile}.
         *
         * <p>The bucket holding the rank value spans {@code (gamma^(i-1), gamma^i]}, so
         * its midpoint is within {@code (gamma-1)/(gamma+1)} of every value inside it --
         * including the exact nearest-rank value.
         */
        double percentile(double percentile) {
            if (count == 0) {
                return 0;
            }
            long rank = Math.max(1, (long) Math.ceil(percentile / 100.0 * count));
            if (zeroes >= rank) {
                return 0;
            }
            long seen = zeroes;
            for (Map.Entry<Long, Long> bucket : buckets.entrySet().stream()
                    .sorted(Map.Entry.comparingByKey()).toList()) {
                seen += bucket.getValue();
                if (seen >= rank) {
                    return valueOf(bucket.getKey());
                }
            }
            return valueOf(buckets.keySet().stream().mapToLong(Long::longValue).max().orElse(0));
        }

        /** Geometric midpoint of bucket {@code index}: {@code gamma^(index - 1/2)}. */
        private double valueOf(long index) {
            return Math.pow(gamma, index - 0.5);
        }

        int bucketCount() {
            return buckets.size();
        }

        /** What the matrix charges: 8 bytes of value plus 8 of count per bucket. */
        long memoryBytes() {
            return (long) (buckets.size() + (zeroes > 0 ? 1 : 0)) * 16;
        }
    }
}
