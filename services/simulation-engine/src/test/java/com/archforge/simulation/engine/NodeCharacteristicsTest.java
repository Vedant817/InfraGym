package com.archforge.simulation.engine;

import com.archforge.contracts.canvas.NodeType;
import com.archforge.contracts.graph.CompiledNode;
import com.archforge.graphcompiler.enrichment.SimulationParameterRegistry;
import com.archforge.graphcompiler.enrichment.SimulationParameters;
import com.archforge.simulation.support.TestGraphs;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * How a node's declared characteristics are resolved.
 *
 * <p>Every test here exists because a specific answer was wrong before. The class
 * exists at all because two components needed the same lookup and their copies had
 * already drifted: the workload generator read only {@code capacity}, the simulator
 * read {@code capacity} then {@code throughput}, and both hard-coded 1000 when nothing
 * matched.
 */
class NodeCharacteristicsTest {

    @Nested
    @DisplayName("sustained rate")
    class SustainedRate {

        @Test
        @DisplayName("reads throughput as well as capacity")
        void readsThroughputMap() {
            // The defect: a cache publishes operationsPerSecond in throughput. Reading
            // only capacity returned the 1 rps floor, so every cache-outage scenario
            // was simulated against a fictitious one-request-per-second Redis.
            NodeCharacteristics cache = NodeCharacteristics.of(TestGraphs.cache("cache"));

            assertThat(cache.sustainedRateRps()).isEqualTo(50000);
            assertThat(cache.declaresThroughput()).isTrue();
        }

        @Test
        @DisplayName("reads capacity when that is where the figure lives")
        void readsCapacityMap() {
            assertThat(NodeCharacteristics.of(TestGraphs.loadBalancer("lb")).sustainedRateRps())
                    .isEqualTo(50000);
            assertThat(NodeCharacteristics.of(TestGraphs.service("api")).sustainedRateRps())
                    .isEqualTo(1000);
        }

        @Test
        @DisplayName("storage is capped by its IOPS ceiling, not only its query rate")
        void storageIsCappedByIops() {
            // DATABASE declares queriesPerSecond 5000 and iops 3000. A disk cannot
            // serve 5000 queries/second on 3000 IOPS, so the physical limit wins.
            NodeCharacteristics db = NodeCharacteristics.of(TestGraphs.database("db"));

            assertThat(db.sustainedRateRps()).isEqualTo(3000);
        }

        @Test
        @DisplayName("a low IOPS figure actually lowers the rating")
        void lowIopsLowersRating() {
            CompiledNode slowStore = TestGraphs.builder("db", NodeType.DATABASE, 0)
                    .capacity("iops", 200)
                    .throughput("queriesPerSecond", 5000)
                    .build();

            assertThat(NodeCharacteristics.of(slowStore).sustainedRateRps()).isEqualTo(200);
        }

        @Test
        @DisplayName("a rate key below the IOPS ceiling is not overridden upward")
        void iopsIsACeilingNotAFloor() {
            CompiledNode fastQueriesOnSlowDisk = TestGraphs.builder("db", NodeType.DATABASE, 0)
                    .capacity("iops", 5000)
                    .throughput("queriesPerSecond", 800)
                    .build();

            assertThat(NodeCharacteristics.of(fastQueriesOnSlowDisk).sustainedRateRps()).isEqualTo(800);
        }

        @Test
        @DisplayName("prefers the read path over the write path on a database")
        void prefersQueriesPerSecond() {
            // Both are declared. queriesPerSecond is listed first, so an OLTP design is
            // sized by the path it actually takes.
            assertThat(NodeCharacteristics.of(TestGraphs.database("db")).sustainedRateRps())
                    .isEqualTo(3000);
        }

        @Test
        @DisplayName("a queue is rated by messages per second")
        void queueRate() {
            assertThat(NodeCharacteristics.of(TestGraphs.queue("q")).sustainedRateRps())
                    .isEqualTo(10000);
        }

        @Test
        @DisplayName("falls back to the declared floor, and admits it")
        void undeclaredRateUsesFloor() {
            NodeCharacteristics bare = NodeCharacteristics.of(
                    TestGraphs.bare("api", NodeType.SERVICE));

            assertThat(bare.declaresThroughput()).isFalse();
            assertThat(bare.sustainedRateRps()).isEqualTo(NodeCharacteristics.UNDECLARED_RATE_RPS);
        }

        @Test
        @DisplayName("never returns zero or a negative rate")
        void neverReturnsNonPositive() {
            for (NodeType type : NodeType.values()) {
                double rate = NodeCharacteristics.of(
                        TestGraphs.builder("n", type, 0).build()).sustainedRateRps();
                assertThat(rate)
                        .as("rate for %s", type)
                        .isGreaterThanOrEqualTo(1.0);
            }
        }

        @Test
        @DisplayName("a zero or negative declared rate is treated as undeclared")
        void ignoresNonPositiveRates() {
            CompiledNode zeroRate = TestGraphs.builder("api", NodeType.SERVICE, 0)
                    .capacity("requestsPerSecond", 0)
                    .build();

            assertThat(NodeCharacteristics.of(zeroRate).declaresThroughput()).isFalse();
        }
    }

    @Nested
    @DisplayName("a rate declared in bandwidth")
    class BandwidthFallback {

        /**
         * {@code STORAGE} publishes exactly one throughput key: {@code throughputMbps}.
         * {@code RATE_KEYS} cannot match it, so the lookup returned null and the object
         * store resolved to the 1 rps floor. That is not one bad node — the workload
         * generator takes the <em>minimum</em> over the bottleneck path, so a single
         * object store pinned the entire architecture to about one request per second.
         * Every run then offered ~1 rps and the whole DAG looked idle.
         */
        private static CompiledNode objectStore(double mbps) {
            return TestGraphs.builder("s3", NodeType.STORAGE, 0)
                    .throughput(NodeCharacteristics.THROUGHPUT_MBPS, mbps)
                    .latency("p50Ms", 10)
                    .build();
        }

        @Test
        @DisplayName("an object store is rated from its declared bandwidth, not the 1 rps floor")
        void storageIsRatedFromBandwidth() {
            NodeCharacteristics store = NodeCharacteristics.of(objectStore(100));

            assertThat(store.sustainedRateRps())
                    .isEqualTo(100 * NodeCharacteristics.REQUESTS_PER_MBIT);
            assertThat(store.declaresThroughput())
                    .as("a value in different units is still a declared value, not a missing one")
                    .isTrue();
        }

        @Test
        @DisplayName("the bandwidth figure is preferred to the floor even when it is small")
        void aNarrowLinkBeatsTheFloor() {
            // 1 Mbps -> 12.5 rps, which is above the floor but 1250x below what a cache
            // on the same edge would take. Skipping the fallback because the number looks
            // small is how the 1 rps floor came back.
            assertThat(NodeCharacteristics.of(objectStore(1)).sustainedRateRps()).isGreaterThan(1.0);
        }

        @Test
        @DisplayName("the same key in the capacity map is honoured")
        void readsCapacityToo() {
            CompiledNode declared = TestGraphs.builder("s3", NodeType.STORAGE, 0)
                    .capacity(NodeCharacteristics.THROUGHPUT_MBPS, 200)
                    .build();

            assertThat(NodeCharacteristics.of(declared).sustainedRateRps())
                    .isEqualTo(200 * NodeCharacteristics.REQUESTS_PER_MBIT);
        }

        @Test
        @DisplayName("a rate key still wins over the bandwidth figure")
        void rateKeyTakesPrecedence() {
            CompiledNode both = TestGraphs.builder("s3", NodeType.STORAGE, 0)
                    .throughput("queriesPerSecond", 900)
                    .throughput(NodeCharacteristics.THROUGHPUT_MBPS, 10)
                    .build();

            assertThat(NodeCharacteristics.of(both).sustainedRateRps()).isEqualTo(900);
        }

        @Test
        @DisplayName("IOPS still caps a bandwidth-derived rate, because IOPS is the physical limit")
        void iopsStillCaps() {
            // 1000 Mbps implies 12 500 rps; a 200 IOPS disk cannot do that whatever the
            // network link allows, so applying the ceiling after the fallback is what
            // keeps the fallback from becoming a new way to overstate storage.
            CompiledNode slowDisk = TestGraphs.builder("s3", NodeType.STORAGE, 0)
                    .capacity("iops", 200)
                    .throughput(NodeCharacteristics.THROUGHPUT_MBPS, 1000)
                    .build();

            assertThat(NodeCharacteristics.of(slowDisk).sustainedRateRps()).isEqualTo(200);
        }
    }

    @Nested
    @DisplayName("clamping of canvas-supplied properties")
    class Clamping {

        @Test
        @DisplayName("a hit rate above 1 is clamped, not obeyed")
        void hitRateClampedHigh() {
            // A user who types 90 meaning 90% otherwise produced a cache that forwards
            // nothing and reports a 100% hit rate, leaving the database behind it
            // apparently unloaded. The clamp inverts the whole model.
            CompiledNode nonsense = TestGraphs.builder("cache", NodeType.CACHE, 0)
                    .property("hitRate", 90)
                    .build();

            assertThat(NodeCharacteristics.of(nonsense).hitRate()).isEqualTo(1.0);
        }

        @Test
        @DisplayName("a negative hit rate is clamped to 0")
        void hitRateClampedLow() {
            CompiledNode nonsense = TestGraphs.builder("cache", NodeType.CACHE, 0)
                    .property("hitRate", -5)
                    .build();

            assertThat(NodeCharacteristics.of(nonsense).hitRate()).isEqualTo(0.0);
        }

        @Test
        @DisplayName("a hit rate of exactly 0 or 1 is left alone")
        void boundariesSurvive() {
            assertThat(NodeCharacteristics.of(TestGraphs.builder("c", NodeType.CACHE, 0)
                    .property("hitRate", 0).build()).hitRate()).isEqualTo(0.0);
            assertThat(NodeCharacteristics.of(TestGraphs.builder("c", NodeType.CACHE, 0)
                    .property("hitRate", 1).build()).hitRate()).isEqualTo(1.0);
        }

        @Test
        @DisplayName("a zero timeout is floored, so a failing component is never 'faster than healthy'")
        void timeoutFloored() {
            CompiledNode instant = TestGraphs.builder("ext", NodeType.EXTERNAL, 0)
                    .property("timeoutMs", 0)
                    .build();

            assertThat(NodeCharacteristics.of(instant).timeoutMs())
                    .isEqualTo(NodeCharacteristics.MIN_TIMEOUT_MS);
        }

        @Test
        @DisplayName("a negative timeout is floored too")
        void negativeTimeoutFloored() {
            CompiledNode impossible = TestGraphs.builder("ext", NodeType.EXTERNAL, 0)
                    .property("timeoutMs", -1000)
                    .build();

            assertThat(NodeCharacteristics.of(impossible).timeoutMs())
                    .isEqualTo(NodeCharacteristics.MIN_TIMEOUT_MS);
        }

        @Test
        @DisplayName("a declared timeout above the default is preserved, not capped to it")
        void largeTimeoutSurvives() {
            // The clamp bounds the nonsense direction only. Clamping 60 000 down to the
            // 5 000 default would silently shorten a deliberate long timeout.
            CompiledNode slow = TestGraphs.builder("ext", NodeType.EXTERNAL, 0)
                    .property("timeoutMs", 60_000)
                    .build();

            assertThat(NodeCharacteristics.of(slow).timeoutMs()).isEqualTo(60_000);
        }

        @Test
        @DisplayName("a NaN hit rate resolves to the floor rather than propagating")
        void nanIsClamped() {
            // Clamp's NaN branch: Math.min/max leave NaN alone, so without the guard a NaN
            // typed on the canvas yields a NaN hit rate, and every miss-rate derivation
            // downstream of it becomes NaN for the whole run.
            CompiledNode broken = TestGraphs.builder("cache", NodeType.CACHE, 0)
                    .property("hitRate", Double.NaN)
                    .build();

            assertThat(NodeCharacteristics.of(broken).hitRate()).isEqualTo(0.0);
        }

        @Test
        @DisplayName("an unparseable value falls back rather than throwing")
        void garbageFallsBack() {
            CompiledNode garbage = TestGraphs.builder("cache", NodeType.CACHE, 0)
                    .property("hitRate", "quite high")
                    .build();

            assertThat(NodeCharacteristics.of(garbage).hitRate())
                    .isEqualTo(NodeCharacteristics.DEFAULT_HIT_RATE);
        }

        @Test
        @DisplayName("every declared rate stays finite and positive across all node types")
        void everyTypeResolves() {
            for (NodeType type : NodeType.values()) {
                NodeCharacteristics traits = NodeCharacteristics.of(
                        TestGraphs.builder("n", type, 0)
                                .throughput(NodeCharacteristics.THROUGHPUT_MBPS, 100)
                                .property("hitRate", 0.5)
                                .property("timeoutMs", 1000)
                                .build());

                assertThat(traits.sustainedRateRps()).as("rate %s", type).isFinite().isPositive();
                assertThat(traits.hitRate()).as("hit rate %s", type).isBetween(0.0, 1.0);
                assertThat(traits.timeoutMs()).as("timeout %s", type).isFinite().isPositive();
            }
        }
    }

    @Nested
    @DisplayName("service time")
    class ServiceTime {

        @Test
        @DisplayName("a database uses readP50Ms, not p50Ms")
        void databaseUsesReadLatency() {
            // The defect: reading only p50Ms left a database -- which declares
            // readP50Ms/writeP50Ms and no p50Ms at all -- on the hard-coded 20 ms
            // fallback, so every design's most interesting component reported a
            // default rather than its own figure.
            NodeCharacteristics db = NodeCharacteristics.of(TestGraphs.database("db"));

            assertThat(db.baseLatencyMs()).isEqualTo(5);
            assertThat(db.declaresLatency()).isTrue();
        }

        @Test
        @DisplayName("a worker uses processingTimeMs")
        void workerUsesProcessingTime() {
            assertThat(NodeCharacteristics.of(TestGraphs.worker("w")).baseLatencyMs()).isEqualTo(100);
        }

        @Test
        @DisplayName("a service uses p50Ms")
        void serviceUsesP50() {
            assertThat(NodeCharacteristics.of(TestGraphs.service("api")).baseLatencyMs()).isEqualTo(20);
        }

        @Test
        @DisplayName("a cache uses p50Ms")
        void cacheUsesP50() {
            assertThat(NodeCharacteristics.of(TestGraphs.cache("cache")).baseLatencyMs()).isEqualTo(1);
        }

        @Test
        @DisplayName("falls back to the declared floor, and admits it")
        void undeclaredLatencyUsesFloor() {
            NodeCharacteristics bare = NodeCharacteristics.of(
                    TestGraphs.bare("api", NodeType.SERVICE));

            assertThat(bare.declaresLatency()).isFalse();
            assertThat(bare.baseLatencyMs()).isEqualTo(NodeCharacteristics.UNDECLARED_LATENCY_MS);
        }
    }

    @Nested
    @DisplayName("concurrency")
    class Concurrency {

        @Test
        @DisplayName("is read from the capacity map")
        void readFromCapacity() {
            NodeCharacteristics worker = NodeCharacteristics.of(TestGraphs.worker("w"));

            assertThat(worker.concurrency()).isEqualTo(10);
            assertThat(worker.hasConcurrencyLimit()).isTrue();
        }

        @Test
        @DisplayName("is absent, not zero, when undeclared")
        void absentWhenUndeclared() {
            NodeCharacteristics service = NodeCharacteristics.of(TestGraphs.service("api"));

            assertThat(service.concurrency()).isZero();
            assertThat(service.hasConcurrencyLimit()).isFalse();
        }
    }

    @Nested
    @DisplayName("behavioural properties")
    class Properties {

        @Test
        @DisplayName("a declared hit rate is read from the enrichment blob")
        void readsHitRate() {
            assertThat(NodeCharacteristics.of(TestGraphs.cache("cache")).hitRate())
                    .isCloseTo(0.8, org.assertj.core.data.Offset.offset(1e-9));
        }

        @Test
        @DisplayName("an integer timeout is read, not cast away")
        void readsIntegerTimeout() {
            // EXTERNAL declares timeoutMs as the integer 5000, not a double. A
            // consumer that assumed Double got a ClassCastException and fell back to
            // the hard-coded default, so timeouts were always 5000 ms whatever the
            // design said.
            assertThat(NodeCharacteristics.of(TestGraphs.external("ext")).timeoutMs())
                    .isEqualTo(5000);
        }

        @Test
        @DisplayName("a double hit rate survives the round trip")
        void readsDoubleProperty() {
            assertThat(NodeCharacteristics.of(TestGraphs.cache("cache")).hitRate()).isNotEqualTo(0.7);
        }

        @Test
        @DisplayName("a missing property falls back rather than throwing")
        void missingPropertyFallsBack() {
            assertThat(NodeCharacteristics.of(TestGraphs.service("api")).hitRate())
                    .isEqualTo(NodeCharacteristics.DEFAULT_HIT_RATE);
            assertThat(NodeCharacteristics.of(TestGraphs.service("api")).timeoutMs())
                    .isEqualTo(NodeCharacteristics.DEFAULT_TIMEOUT_MS);
        }

        @Test
        @DisplayName("a queue bound is read from queueSize")
        void readsQueueBound() {
            assertThat(NodeCharacteristics.of(TestGraphs.worker("w")).queueBound()).isEqualTo(1000);
        }

        @Test
        @DisplayName("an unbounded queue reports unbounded, not zero")
        void unboundedQueue() {
            assertThat(NodeCharacteristics.of(TestGraphs.service("api")).queueBound())
                    .isEqualTo(Double.MAX_VALUE);
        }
    }

    @Nested
    @DisplayName("failure semantics by role")
    class Roles {

        @Test
        @DisplayName("only a cache passes its load through when it fails")
        void cacheIsTheOnlyPassThrough() {
            assertThat(NodeCharacteristics.of(TestGraphs.cache("cache")).passesThroughOnFailure()).isTrue();

            assertThat(NodeCharacteristics.of(TestGraphs.service("api")).passesThroughOnFailure()).isFalse();
            assertThat(NodeCharacteristics.of(TestGraphs.database("db")).passesThroughOnFailure()).isFalse();
            assertThat(NodeCharacteristics.of(TestGraphs.queue("q")).passesThroughOnFailure()).isFalse();
        }

        @Test
        @DisplayName("a queue absorbs a burst; a synchronous component rejects it")
        void bufferingIsDerivedFromRole() {
            assertThat(NodeCharacteristics.of(TestGraphs.queue("q")).buffers()).isTrue();
            assertThat(NodeCharacteristics.of(TestGraphs.cache("cache")).buffers()).isTrue();

            assertThat(NodeCharacteristics.of(TestGraphs.service("api")).buffers()).isFalse();
            assertThat(NodeCharacteristics.of(TestGraphs.database("db")).buffers()).isFalse();
        }

        @Test
        @DisplayName("a caller blocks on a fail-stop component but not on a stalled consumer")
        void callerBlocking() {
            assertThat(NodeCharacteristics.of(TestGraphs.service("api")).callerBlocksOnFailure()).isTrue();
            assertThat(NodeCharacteristics.of(TestGraphs.database("db")).callerBlocksOnFailure()).isTrue();
            // A producer's enqueue still succeeds when consumers stall; the backlog is
            // the signal, which is exactly why consumer lag is invisible to producers.
            assertThat(NodeCharacteristics.of(TestGraphs.queue("q")).callerBlocksOnFailure()).isFalse();
        }

        @Test
        @DisplayName("a cache is not reported as storage utilisation")
        void cacheIsExcludedFromStorageMetrics() {
            assertThat(NodeCharacteristics.typeIsStorage(NodeType.DATABASE)).isTrue();
            assertThat(NodeCharacteristics.typeIsStorage(NodeType.STORAGE)).isTrue();
            assertThat(NodeCharacteristics.typeIsStorage(NodeType.CACHE)).isFalse();
        }
    }

    /**
     * Every type the graph compiler can publish, resolved by the production lookup.
     *
     * <p><b>Why a table and not more examples.</b> The tests above each pin one
     * defect on one hand-built node; none of them can notice a registry entry that
     * stops declaring a latency, because no fixture reads the registry. The research
     * matrix (2.2) asks for exactly that: a table of every node type from
     * {@link SimulationParameterRegistry} with {@code sustainedRateRps()} recomputed
     * by hand. A value merely copied into a fixture proves nothing when it changes;
     * reading the registry makes the registry's change fail here, in the module that
     * consumes it.
     *
     * <p><b>What the hand computation is.</b> Per type, the rate is the first of
     * {@link NodeCharacteristics#RATE_KEYS} present in capacity or throughput,
     * capped for storage by {@code iops / IOPS_PER_SMALL_READ} (or, with no rate key,
     * derived from {@code throughputMbps}), floored at one; the service time is the
     * first of the type's {@link NodeCharacteristics#latencyKeys}. Each row below is
     * that arithmetic written out from the registry's published numbers, not from
     * what the code returns -- if the registry changes, the row is wrong and the
     * failure names the type.
     *
     * <p><b>What it found.</b> Nothing to fix: all 14 types declare both a rate and
     * a latency, every resolved value equals the hand computation, and the
     * concurrency cap never binds below the advertised rate -- it is exact for the
     * worker (10 workers / 100 ms = 100/s) and has 2x headroom on the function
     * (100 / 50 ms = 2 000/s against a declared 1 000). The table is recorded in
     * {@code docs/BENCHMARKS.md} 20; this test is the regression guard.
     */
    @Nested
    @DisplayName("every type the compiler publishes")
    class RegistryTable {

        /** One hand-computed row: the rate and service time the registry's numbers imply. */
        private record Expected(double rateRps, double latencyMs) {
        }

        private final SimulationParameterRegistry registry = new SimulationParameterRegistry();

        /** A compiled node carrying exactly what the registry publishes for its type. */
        private CompiledNode compiled(NodeType type) {
            SimulationParameters parameters = registry.getParameters(type);
            TestGraphs.Builder builder = TestGraphs.builder(type.getValue(), type, 0);
            parameters.getCapacity().forEach(builder::capacity);
            parameters.getLatency().forEach(builder::latency);
            parameters.getThroughput().forEach(builder::throughput);
            parameters.getProperties().forEach(builder::property);
            return builder.build();
        }

        /**
         * The hand computation, one exhaustive row per type.
         *
         * <p>A switch expression rather than a map on purpose: adding a
         * {@link NodeType} stops this test compiling until its row is derived, so a
         * new type cannot arrive with no expectation and quietly pass on the
         * 1 rps / 1 ms floors.
         */
        private Expected handComputed(NodeType type) {
            return switch (type) {
                // requestsPerSecond 100 000 (both maps); no storage ceiling; p50Ms 1
                case CLIENT -> new Expected(100_000, 1);
                // requestsPerSecond 1 000; p50Ms 20
                case SERVICE -> new Expected(1_000, 20);
                // operationsPerSecond 50 000 (throughput); p50Ms 1
                case CACHE -> new Expected(50_000, 1);
                // queriesPerSecond 5 000 capped by iops 3 000 (one IOPS per small read); readP50Ms 5
                case DATABASE -> new Expected(3_000, 5);
                // messagesPerSecond 10 000; p50Ms 5
                case QUEUE -> new Expected(10_000, 5);
                // requestsPerSecond 50 000; p50Ms 1
                case LOAD_BALANCER -> new Expected(50_000, 1);
                // requestsPerSecond 100 000 (throughput); p50Ms 10
                case CDN -> new Expected(100_000, 10);
                // tasksPerSecond 100; processingTimeMs 100
                case WORKER -> new Expected(100, 100);
                // requestsPerSecond 100; p50Ms 100
                case EXTERNAL -> new Expected(100, 100);
                // requestsPerSecond 10 000; p50Ms 5
                case GATEWAY -> new Expected(10_000, 5);
                // requestsPerSecond 1 000; p50Ms 10
                case AUTH -> new Expected(1_000, 10);
                // metricsPerSecond 1 000; p50Ms 50
                case MONITORING -> new Expected(1_000, 50);
                // invocationsPerSecond 1 000; processingTimeMs absent, coldStartMs is a
                // property, so p50Ms 50 is the type-appropriate key
                case FUNCTION -> new Expected(1_000, 50);
                // no rate key: throughputMbps 100 -> 1 250, under the 10 000 IOPS ceiling; p50Ms 5
                case STORAGE -> new Expected(1_250, 5);
            };
        }

        @Test
        @DisplayName("every type resolves to its hand-computed rate and its own latency key")
        void everyTypeMatchesTheHandComputation() {
            for (NodeType type : NodeType.values()) {
                NodeCharacteristics traits = NodeCharacteristics.of(compiled(type));
                Expected expected = handComputed(type);

                assertThat(traits.declaresThroughput())
                        .as("throughput declared for %s", type).isTrue();
                assertThat(traits.declaresLatency())
                        .as("latency declared for %s", type).isTrue();
                assertThat(traits.sustainedRateRps())
                        .as("rate for %s", type).isEqualTo(expected.rateRps());
                assertThat(traits.baseLatencyMs())
                        .as("service time for %s", type).isEqualTo(expected.latencyMs());

                List<String> keys = NodeCharacteristics.latencyKeys(type);
                Double declared = keys.stream()
                        .map(registry.getParameters(type).getLatency()::get)
                        .filter(Objects::nonNull)
                        .findFirst().orElse(null);
                assertThat(declared)
                        .as("registry declares a latency key for %s", type).isNotNull();
                // The flag, not the value, is what distinguishes a declared 1 ms from
                // the 1 ms floor: client, cache and load balancer declare exactly it.
                assertThat(traits.baseLatencyMs())
                        .as("%s is served by its own key, not the floor", type)
                        .isEqualTo(declared);
            }
        }

        @Test
        @DisplayName("the concurrency cap never binds below the advertised rate")
        void concurrencyCapIsNotASecondSilentRate() {
            Map<NodeType, Double> attainableRps = new EnumMap<>(NodeType.class);
            for (NodeType type : NodeType.values()) {
                NodeCharacteristics traits = NodeCharacteristics.of(compiled(type));
                if (!traits.hasConcurrencyLimit()) {
                    continue;
                }
                // Requests per second the cap allows: in-flight requests x (1000 ms /
                // service time), the same arithmetic DiscreteEventSimulator uses per tick.
                double byConcurrency = traits.concurrency() * 1000.0 / traits.baseLatencyMs();
                attainableRps.put(type, byConcurrency);
                assertThat(byConcurrency)
                        .as("concurrency x service time for %s", type)
                        .isGreaterThanOrEqualTo(traits.sustainedRateRps());
            }

            assertThat(attainableRps.keySet())
                    .as("only the types whose registry entry declares concurrency")
                    .containsExactlyInAnyOrder(NodeType.WORKER, NodeType.FUNCTION);
            // The worker's two declarations describe one capacity exactly...
            assertThat(attainableRps.get(NodeType.WORKER)).isEqualTo(100.0);
            // ...while the function's concurrency is not the binding limit: the
            // advertised 1 000/s is served with the cap at half its capacity.
            assertThat(attainableRps.get(NodeType.FUNCTION)).isEqualTo(2_000.0);
        }
    }
}
