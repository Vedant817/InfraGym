package com.archforge.simulation.engine;

import com.archforge.contracts.canvas.NodeType;
import com.archforge.contracts.graph.CompiledGraph;
import com.archforge.contracts.graph.CompiledNode;
import com.archforge.contracts.lifecycle.MetricNames;
import com.archforge.contracts.stats.Distribution;
import com.archforge.simulation.support.TestGraphs;
import com.archforge.simulation.workload.WorkloadProfile;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

/**
 * The simulation's queueing model against the textbook answers, at three utilisations.
 *
 * <h2>Why this exists</h2>
 * The research matrix ({@code docs/FEATURE_RESEARCH.md} 3.1) called this the highest-payoff
 * unchecked claim in the product: the engine is the core of everything the product reports,
 * and it had never been compared with a known queueing result. The plan there is a single
 * bottleneck driven at {@code rho = 0.5 / 0.8 / 0.95}, with p50 and p99 against M/M/c,
 * M/D/1 and Kingman's approximation, and the criterion {@code < 10%} error at p50 and
 * {@code < 25%} at p99.
 *
 * <h2>What is measured</h2>
 * A one-node graph -- a load balancer with sustained rate {@code C} and service time
 * {@code S = 1/C} -- offered a flat {@code rho * C} for {@link #TICKS} one-second ticks
 * with a fixed seed. p50/p99 are nearest-rank over the node's per-tick end-to-end latency
 * samples ({@link Distribution}, the same implementation the aggregator uses), and
 * {@code Lq} is the mean queue depth the node reports.
 *
 * <p><b>Why a load balancer.</b> A lone {@code SERVICE} is not an entry point
 * ({@code canBeEntryPoint} is network/edge only), so with no upstream it is offered
 * nothing at all and the benchmark would measure an idle node. A load balancer is both
 * the traffic root and the sink of a one-node graph, so its declared latency is exactly
 * the service under test with nothing upstream to subtract.
 *
 * <h2>The analytical side</h2>
 * All three models describe the same system: one server, mean service time
 * {@code S}, utilisation {@code rho}.
 * <ul>
 *   <li><b>M/M/c</b> -- Erlang C for the probability of waiting, exponential service and
 *       exponential residual wait; inverted numerically. With {@code c = 1} it reduces to
 *       the exact M/M/1 sojourn, which is exponential with mean {@code S/(1-rho)} and is
 *       asserted against that closed form below.</li>
 *   <li><b>M/D/1</b> -- the departure-epoch chain {@code N' = max(0, N-1) + Poisson(rho)}
 *       solved to its stationary distribution, then the sojourn of an arrival that sees
 *       {@code n} in system: {@code n*S + Uniform(0,S)} (Poisson arrivals see time
 *       averages, and the residual of a deterministic service is uniform). Exact up to
 *       the numerical tolerance, not an approximation; its mean is asserted against
 *       {@code rho^2 / 2(1-rho)}.</li>
 *   <li><b>Kingman</b> -- the G/G/1 heavy-traffic approximation
 *       {@code Wq ~ Exp(rho/(1-rho) * (Ca^2 + Cs^2)/2 * S)}. Poisson arrivals
 *       ({@code Ca^2 = 1}) and deterministic service ({@code Cs^2 = 0}) are used so it
 *       shares M/D/1's mean and differs only in the tail shape it assumes -- comparing
 *       it with different variabilities would make the rows incomparable.</li>
 * </ul>
 *
 * <h2>What the benchmark found</h2>
 * The engine is a deterministic fluid model, not a stochastic queue: arrivals are a flat
 * rate and a component completes a constant volume per tick, so below capacity the queue
 * is empty on every tick and the only randomness is the +/-30% service-time jitter. Its
 * measured p50/p99 are therefore the service path ({@code ~1.15 S} and {@code ~1.30 S})
 * at <em>every</em> rho, while every analytical model grows without bound as rho
 * approaches one. No model is inside the 10%/25% band at any rho. The cause is not a
 * defect to patch -- {@link DiscreteEventSimulator#pathLatency} deliberately excludes
 * queueing delay and reports backlog as {@code queue_depth}/{@code queue_age_ms} -- so
 * the assertions pin the mechanism (latency independent of utilisation) rather than
 * pretending the numbers agree. If the latency ever starts growing with rho, this test
 * fails and the recorded decision must be revisited.
 */
class QueueingModelBenchmarkTest {

    /** Utilisation points from the research matrix's benchmark plan. */
    private static final double[] RHOS = {0.5, 0.8, 0.95};

    /** The bottleneck's sustained rate: one request per 10 ms. */
    private static final double CAPACITY_RPS = 100.0;

    /** Service time implied by the capacity, in seconds and milliseconds. */
    private static final double SERVICE_SECONDS = 1.0 / CAPACITY_RPS;
    private static final double SERVICE_MS = SERVICE_SECONDS * 1000.0;

    /**
     * One-second ticks, four thousand of them.
     *
     * <p>Below {@link ComponentState#MAX_SAMPLES} (4096), so the sample buffer never
     * decimates: every tick contributes exactly one latency sample and the nearest-rank
     * p99 is the 3960th of 4000 observed values rather than a subset of a thinned buffer.
     */
    private static final long TICK_MS = 1_000L;
    private static final int TICKS = 4_000;

    /** Fixed so the jitter sequence -- the only randomness in the run -- is reproducible. */
    private static final long SEED = 42L;

    /** States kept when solving the M/D/1 chain. Its tail decays faster than geometric. */
    private static final int MD1_STATES = 512;

    /** Iteration cap for the M/D/1 power iteration; exceeding it is a failure, not a result. */
    private static final int MD1_MAX_ITERATIONS = 20_000;

    // ------------------------------------------------------------------ the run

    @Test
    @DisplayName("single bottleneck against M/M/c, M/D/1 and Kingman at rho 0.5, 0.8, 0.95")
    void queueingModelAgainstAnalyticalFormulas() {
        List<Double> p50ByRho = new ArrayList<>();
        List<Double> p99ByRho = new ArrayList<>();

        for (double rho : RHOS) {
            Measured measured = measure(rho);
            List<Prediction> predictions = List.of(
                    mmc(rho, SERVICE_SECONDS, 1),
                    md1(rho, SERVICE_SECONDS),
                    kingman(rho, SERVICE_SECONDS));

            printBlock(rho, measured, predictions);

            // --- the run really was the experiment the table claims it was ---------
            assertThat(measured.meanUtilization())
                    .as("the bottleneck must be driven at rho=%.2f", rho)
                    .isCloseTo(rho, within(1e-9));
            assertThat(measured.failedTotal())
                    .as("a fluid queue below capacity rejects nothing at rho=%.2f", rho)
                    .isZero();
            assertThat(measured.servedTotal())
                    .as("and serves everything it was offered")
                    .isCloseTo(measured.offeredTotal(), within(1e-6));
            assertThat(measured.meanQueueDepth())
                    .as("a deterministic fluid queue is empty at every rho below one")
                    .isZero();

            // --- the analytical side agrees with its own closed forms --------------
            Prediction mm1 = predictions.get(0);
            assertThat(mm1.meanQueue())
                    .as("M/M/1 Lq = rho^2/(1-rho)")
                    .isCloseTo(rho * rho / (1 - rho), within(1e-9));
            assertThat(mm1.p50Ms())
                    .as("M/M/1 sojourn is exponential with mean S/(1-rho)")
                    .isCloseTo(Math.log(2) * SERVICE_MS / (1 - rho), within(1e-9));
            assertThat(mm1.p99Ms())
                    .isCloseTo(Math.log(100) * SERVICE_MS / (1 - rho), within(1e-9));
            assertThat(predictions.get(1).meanQueue())
                    .as("the solved M/D/1 chain must reproduce Lq = rho^2/2(1-rho)")
                    .isCloseTo(rho * rho / (2 * (1 - rho)), within(1e-6));
            assertThat(predictions.get(2).meanQueue())
                    .as("Kingman shares M/D/1's mean by construction")
                    .isCloseTo(rho * rho / (2 * (1 - rho)), within(1e-9));

            // --- the decision rule from the matrix --------------------------------
            // Validated only if some model is within 10% at p50 AND 25% at p99.
            boolean validated = predictions.stream().anyMatch(prediction ->
                    Math.abs(relativeError(measured.p50Ms(), prediction.p50Ms())) < 0.10
                            && Math.abs(relativeError(measured.p99Ms(), prediction.p99Ms())) < 0.25);
            assertThat(validated)
                    .as("rho=%.2f: no analytical model is within the 10%%/25%% band, so the "
                            + "engine is not validated as a stochastic queue", rho)
                    .isFalse();

            p50ByRho.add(measured.p50Ms());
            p99ByRho.add(measured.p99Ms());
        }

        // The mechanism, as an assertion: latency is the declared service path plus
        // bounded jitter, and carries no term that depends on utilisation. The seed
        // fixes the jitter draws, so the percentiles are *identical* at every rho.
        assertThat(p50ByRho).containsOnly(p50ByRho.get(0));
        assertThat(p99ByRho).containsOnly(p99ByRho.get(0));

        // And they sit inside the deterministic jitter envelope [S, 1.3 S].
        double ceiling = SERVICE_MS * (1 + DiscreteEventSimulator.JITTER_FRACTION);
        assertThat(p50ByRho.get(0)).isBetween(SERVICE_MS, ceiling);
        assertThat(p99ByRho.get(0)).isBetween(SERVICE_MS, ceiling);
    }

    // ------------------------------------------------------------- the simulator

    /** One rho's measured outcome, in milliseconds and requests. */
    private record Measured(double p50Ms, double p99Ms, double meanQueueDepth,
                            double meanUtilization, double offeredTotal, double servedTotal,
                            double failedTotal) {
    }

    /**
     * Runs the single-bottleneck graph at one utilisation.
     *
     * <p>The workload multiplier is rho against the graph's own nominal capacity, which is
     * how the production generator drives it: phases are relative to the design, never
     * absolute rates.
     */
    private static Measured measure(double rho) {
        CompiledGraph graph = TestGraphs.graph("Single bottleneck",
                List.of(TestGraphs.builder("bottleneck", NodeType.LOAD_BALANCER, 0)
                        .capacity("requestsPerSecond", CAPACITY_RPS)
                        .concurrency(1)
                        .latency("p50Ms", SERVICE_MS)
                        .build()),
                List.of());
        WorkloadProfile workload = new WorkloadProfile(
                List.of(new WorkloadProfile.Phase("steady", TICKS, rho, rho, false)), TICKS);

        DiscreteEventSimulator simulator = new DiscreteEventSimulator(
                graph, workload, List.of(), CAPACITY_RPS, SEED, TICK_MS);
        Recorder recorder = new Recorder();
        simulator.run(TICKS, recorder);

        Distribution latencies = Distribution.of(recorder.latencies());
        return new Measured(latencies.p50(), latencies.p99(),
                recorder.meanQueueDepth(), recorder.meanUtilization(),
                simulator.totalOffered(), simulator.totalServed(), simulator.totalFailed());
    }

    /** One tick's settled values, read from the state the observer is handed. */
    private record TickSample(double latencyMs, double queueDepth, double utilization) {
    }

    /**
     * Keeps the per-tick latency, queue depth and utilisation.
     *
     * <p>Taken on the latency sample because that is published exactly once per tick per
     * component, after the tick's queue and rates are settled -- so the three values
     * describe the same tick rather than three moments of it.
     */
    private static final class Recorder implements TickObserver {
        private final List<TickSample> samples = new ArrayList<>();

        @Override
        public void onSample(CompiledNode node, ComponentState state, String metricName,
                             double value, long tick, String phase, boolean failing) {
            if (MetricNames.LATENCY_MS.equals(metricName)) {
                samples.add(new TickSample(value, state.getQueueDepth(), state.getLastUtilization()));
            }
        }

        double[] latencies() {
            return samples.stream().mapToDouble(TickSample::latencyMs).toArray();
        }

        double meanQueueDepth() {
            return samples.stream().mapToDouble(TickSample::queueDepth).average().orElse(0);
        }

        double meanUtilization() {
            return samples.stream().mapToDouble(TickSample::utilization).average().orElse(0);
        }
    }

    // ------------------------------------------------- the analytical predictions

    /** One model's prediction, in milliseconds and mean requests waiting. */
    private record Prediction(String name, double p50Ms, double p99Ms, double meanQueue) {
    }

    /**
     * M/M/c sojourn percentiles: Erlang C for the wait probability, then exponential
     * waiting plus exponential service, convolved and inverted numerically.
     *
     * <p>{@code a = rho*c} is the offered load in Erlangs and {@code c*mu - lambda} is
     * the rate at which a waiting customer is drained once all servers are busy -- the
     * two numbers Erlang C is built from.
     */
    private static Prediction mmc(double rho, double serviceSeconds, int servers) {
        double mu = 1 / serviceSeconds;
        double offeredErlangs = rho * servers;
        double waitProbability = erlangC(offeredErlangs, servers);
        double drainRate = mu * (servers - offeredErlangs);
        double meanWait = waitProbability / drainRate;

        return new Prediction("M/M/c (c=" + servers + ")",
                mmcPercentile(0.50, rho, serviceSeconds, servers) * 1000,
                mmcPercentile(0.99, rho, serviceSeconds, servers) * 1000,
                offeredErlangs * meanWait / serviceSeconds);
    }

    /**
     * Erlang C: the probability an arrival waits, for {@code c} servers and {@code a}
     * Erlangs of offered load.
     *
     * <p>Written as {@code (a^c/c!) / (sum_{k<c} a^k/k! * (1-rho) + a^c/c!)} -- the
     * textbook ratio with numerator and denominator multiplied by {@code 1-rho} -- so it
     * stays finite at {@code rho -> 1} where the usual form is {@code 0/0}.
     */
    private static double erlangC(double offeredErlangs, int servers) {
        double sum = 0;
        double term = 1; // a^k / k!
        for (int k = 0; k < servers; k++) {
            if (k > 0) {
                term *= offeredErlangs / k;
            }
            sum += term;
        }
        term *= offeredErlangs / servers; // a^c / c!
        double rho = offeredErlangs / servers;
        return term / (sum * (1 - rho) + term);
    }

    /**
     * Sojourn CDF for M/M/c: {@code P(Wq + S <= t)} with
     * {@code P(Wq > x) = ErlangC * exp(-(c*mu - lambda)*x)} and {@code S ~ Exp(mu)}.
     *
     * <p>Convolved in closed form rather than integrated numerically, so the inversion
     * below is exact up to the binary search.
     */
    private static double mmcCdf(double t, double rho, double serviceSeconds, int servers) {
        double mu = 1 / serviceSeconds;
        double offeredErlangs = rho * servers;
        double waitProbability = erlangC(offeredErlangs, servers);
        double drainRate = mu * (servers - offeredErlangs);

        double served = 1 - Math.exp(-mu * t);
        double integral = Math.abs(drainRate - mu) < 1e-12
                ? t
                : (Math.exp((drainRate - mu) * t) - 1) / (drainRate - mu);
        return served - waitProbability * mu * Math.exp(-drainRate * t) * integral;
    }

    /** Inverts {@link #mmcCdf} by bisection; the CDF is monotone and reaches 1. */
    private static double mmcPercentile(double target, double rho, double serviceSeconds, int servers) {
        double low = 0;
        double high = serviceSeconds;
        while (mmcCdf(high, rho, serviceSeconds, servers) < target) {
            high *= 2;
        }
        for (int i = 0; i < 200; i++) {
            double mid = (low + high) / 2;
            if (mmcCdf(mid, rho, serviceSeconds, servers) < target) {
                low = mid;
            } else {
                high = mid;
            }
        }
        return high;
    }

    /**
     * M/D/1 sojourn percentiles from the exact departure-epoch chain.
     *
     * <p>{@code N' = max(0, N-1) + A} with {@code A ~ Poisson(rho)}: during one service
     * interval a Poisson number of arrivals join. An arrival sees the time-stationary
     * distribution (PASTA). Seeing {@code n >= 1} means one customer is in service, with
     * a uniformly distributed residual because arrivals are Poisson, and {@code n-1}
     * queue ahead of it -- so the sojourn is {@code n*S + Uniform(0,S)}.
     */
    private static Prediction md1(double rho, double serviceSeconds) {
        double[] stationary = md1Stationary(rho);

        double meanWait = 0;
        for (int n = 1; n < stationary.length; n++) {
            meanWait += stationary[n] * (n - 0.5) * serviceSeconds;
        }

        return new Prediction("M/D/1",
                md1Percentile(0.50, serviceSeconds, stationary) * 1000,
                md1Percentile(0.99, serviceSeconds, stationary) * 1000,
                rho * meanWait / serviceSeconds);
    }

    /**
     * Stationary distribution of the M/D/1 departure chain by power iteration.
     *
     * <p>Started from the M/M/1 geometric shape rather than a point mass: it already has
     * the right order of magnitude and a heavier tail, so mass moves inward instead of
     * taking thousands of iterations to diffuse out. Truncation is safe because the
     * M/D/1 tail decays faster than geometric -- the chain's generating function has no
     * root in (0,1) -- and the caller's mean check would expose it if it were not.
     *
     * <p>Not converging is thrown, never returned: a silently unconverged distribution
     * would print a plausible table and decide the research entry on it.
     */
    private static double[] md1Stationary(double rho) {
        double[] arrivals = poissonWeights(rho);
        double[] pi = new double[MD1_STATES + 1];
        for (int n = 0; n <= MD1_STATES; n++) {
            pi[n] = (1 - rho) * Math.pow(rho, n);
        }

        double delta = Double.MAX_VALUE;
        int iteration = 0;
        while (iteration < MD1_MAX_ITERATIONS && delta > 1e-13) {
            double[] next = new double[MD1_STATES + 1];
            for (int n = 0; n <= MD1_STATES; n++) {
                double mass = pi[n];
                if (mass == 0) {
                    continue;
                }
                int base = Math.max(0, n - 1);
                for (int k = 0; k < arrivals.length && base + k <= MD1_STATES; k++) {
                    next[base + k] += mass * arrivals[k];
                }
            }
            delta = 0;
            for (int n = 0; n <= MD1_STATES; n++) {
                delta += Math.abs(next[n] - pi[n]);
            }
            pi = next;
            iteration++;
        }
        if (delta > 1e-13) {
            throw new IllegalStateException("M/D/1 chain did not converge at rho=" + rho
                    + " after " + iteration + " iterations (delta " + delta + ")");
        }

        double total = 0;
        for (double mass : pi) {
            total += mass;
        }
        for (int n = 0; n < pi.length; n++) {
            pi[n] /= total;
        }
        return pi;
    }

    /** M/D/1 sojourn CDF: a point mass at {@code S} plus the residual-service mixture. */
    private static double md1Cdf(double t, double serviceSeconds, double[] stationary) {
        double cdf = t >= serviceSeconds ? stationary[0] : 0;
        for (int n = 1; n < stationary.length; n++) {
            double progress = (t - n * serviceSeconds) / serviceSeconds;
            if (progress <= 0) {
                break;
            }
            cdf += stationary[n] * Math.min(1, progress);
        }
        return Math.min(1, cdf);
    }

    /** Inverts {@link #md1Cdf} by bisection over the full truncated support. */
    private static double md1Percentile(double target, double serviceSeconds, double[] stationary) {
        double low = 0;
        double high = stationary.length * serviceSeconds;
        for (int i = 0; i < 200; i++) {
            double mid = (low + high) / 2;
            if (md1Cdf(mid, serviceSeconds, stationary) < target) {
                low = mid;
            } else {
                high = mid;
            }
        }
        return high;
    }

    /**
     * Poisson(rho) weights down to a term below 1e-18.
     *
     * <p>Bounded by the term, not by {@code 1 - total}: the running sum stops making
     * progress at one ulp above 1 (around 2.2e-16), so a tail test at 1e-16 never
     * terminates for some means -- it looped forever at rho=0.95 and exhausted the heap
     * building an infinite list of underflowing terms.
     */
    private static double[] poissonWeights(double mean) {
        List<Double> weights = new ArrayList<>();
        double term = Math.exp(-mean);
        weights.add(term);
        int k = 0;
        while (term > 1e-18) {
            k++;
            term *= mean / k;
            weights.add(term);
        }
        double[] result = new double[weights.size()];
        for (int i = 0; i < result.length; i++) {
            result[i] = weights.get(i);
        }
        return result;
    }

    /**
     * Kingman's heavy-traffic approximation for the waiting time.
     *
     * <p>{@code Wq ~ Exp(rho/(1-rho) * (Ca^2 + Cs^2)/2 * S)}. The variabilities are
     * Poisson arrivals and deterministic service, the same assumption M/D/1 makes, so
     * this row isolates Kingman's exponential-tail approximation from the exact
     * distribution above.
     */
    private static Prediction kingman(double rho, double serviceSeconds) {
        double arrivalVariability = 1.0;
        double serviceVariability = 0.0;
        double meanWait = rho / (1 - rho)
                * (arrivalVariability + serviceVariability) / 2
                * serviceSeconds;

        return new Prediction("Kingman",
                (serviceSeconds + Math.log(2) * meanWait) * 1000,
                (serviceSeconds + Math.log(100) * meanWait) * 1000,
                rho * meanWait / serviceSeconds);
    }

    // ---------------------------------------------------------------- the table

    private static void printBlock(double rho, Measured measured, List<Prediction> predictions) {
        System.out.printf(Locale.ROOT,
                "%n rho=%.2f  capacity %.0f rps, service %.2f ms, %d ticks, seed %d%n",
                rho, CAPACITY_RPS, SERVICE_MS, TICKS, SEED);
        System.out.printf(Locale.ROOT,
                "   %-14s %9s %9s %8s %9s %9s %8s %9s %9s%n",
                "model", "p50 model", "p50 meas", "p50 err", "p99 model", "p99 meas",
                "p99 err", "Lq model", "Lq meas");
        for (Prediction prediction : predictions) {
            System.out.printf(Locale.ROOT,
                    "   %-14s %9.3f %9.3f %7.1f%% %9.3f %9.3f %7.1f%% %9.3f %9.3f%n",
                    prediction.name(),
                    prediction.p50Ms(), measured.p50Ms(),
                    relativeError(measured.p50Ms(), prediction.p50Ms()) * 100,
                    prediction.p99Ms(), measured.p99Ms(),
                    relativeError(measured.p99Ms(), prediction.p99Ms()) * 100,
                    prediction.meanQueue(), measured.meanQueueDepth());
        }
    }

    /** {@code (measured - model) / model}: positive means the model under-predicted. */
    private static double relativeError(double measured, double model) {
        return (measured - model) / model;
    }
}
