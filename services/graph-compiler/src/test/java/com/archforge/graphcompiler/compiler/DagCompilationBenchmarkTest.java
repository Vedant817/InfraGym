package com.archforge.graphcompiler.compiler;

import com.archforge.contracts.canvas.CanvasEdge;
import com.archforge.contracts.canvas.CanvasNode;
import com.archforge.contracts.canvas.NodeType;
import com.archforge.contracts.canvas.Topology;
import com.archforge.contracts.graph.CompiledGraph;
import com.archforge.contracts.graph.CompiledNode;
import com.archforge.graphcompiler.enrichment.GraphEnrichmentPipeline;
import com.archforge.graphcompiler.enrichment.GraphMetadataGenerator;
import com.archforge.graphcompiler.enrichment.NodeEnricher;
import com.archforge.graphcompiler.enrichment.SimulationParameterRegistry;
import com.archforge.graphcompiler.enrichment.SimulationParameters;
import com.archforge.graphcompiler.exception.CompilationException;
import com.archforge.graphcompiler.support.TestTopologies;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Cost of the final compile stage at the legal limits, and whether any node type
 * reaches the simulator without declared characteristics.
 *
 * <h2>Why this exists</h2>
 * The research matrix ({@code docs/FEATURE_RESEARCH.md} 2.5) records DAG compilation
 * and enrichment as KEEP on the argument that failing loudly on an unknown node type
 * is the right contract -- but it had no numbers and no test that the loud rule is
 * complete. The entry's criterion is two-sided: p99 under 20 ms at 500 nodes, and
 * <em>zero silent defaults</em>. The second half is the one an argument cannot settle:
 * {@code SimulationParameterRegistry.getParameters} answers
 * {@link SimulationParameters#empty()} for a type it has no entry for, which is a
 * perfectly silent default, and {@code NodeCharacteristics} in the simulation engine
 * then floors that node at 1 rps / 1 ms. A type missing from the registry therefore
 * looks healthy in every test that only exercises declared types.
 *
 * <h2>What is measured</h2>
 * The production {@link DagCompiler} over a prepared {@link InternalGraph}: 500 nodes
 * (the {@code SchemaValidator} maximum) and exactly 2 000 edges, cycling through
 * <em>every</em> {@link NodeType} so the registry is asked for each one, with every
 * node carrying an override in each routing slot plus {@code recoveryTimeMs}. The
 * graph is built and sorted once outside the timed region -- construction and sorting
 * have their own entries -- and then compiled {@link #WARMUP_RUNS} times for warmup and
 * {@link #MEASURED_RUNS} times for the percentiles (nearest-rank, matching the
 * platform's {@code Distribution}).
 *
 * <p>The assertions that carry the "zero silent defaults" half run on one untimed
 * compile: every compiled node has a non-empty capacity and latency profile, every
 * type in {@link NodeType#values()} has registry defaults at all, every override is
 * routed to the slot its key declares (and <em>not</em> left in {@code properties}),
 * and {@code recoveryTimeMs} reaches its dedicated field. The counterexample test
 * feeds the compiler a node whose type is not a {@link NodeType} and requires a
 * {@link CompilationException} that names both the node and the type -- never a
 * defaulted node.
 *
 * <h2>What the benchmark found</h2>
 * The timing clears the budget with headroom (p99 10.8 ms against 20), and the
 * "every type" check failed on exactly one: {@code CLIENT} had no registry entry, so
 * a client node in a canvas compiled with empty capacity and latency and the
 * simulator rated the whole design at its 1 rps floor -- and {@code CLIENT} is an
 * entry point, so it sits on the bottleneck path. The registry now declares it. The
 * table and the reading live in {@code docs/BENCHMARKS.md} 19.
 */
class DagCompilationBenchmarkTest {

    private static final int MAX_NODES = 500;
    private static final int MAX_EDGES = 2_000;

    /** Warmup long enough for C2 to compile the enrichment and compile loops. */
    private static final int WARMUP_RUNS = 200;
    private static final int MEASURED_RUNS = 1_000;

    /** The research matrix's criterion for this entry. */
    private static final double P99_BUDGET_MS = 20.0;

    /** One override per routing slot, so every branch of the merge is exercised. */
    private static final double OVERRIDE_RPS = 1_234.0;
    private static final double OVERRIDE_P99_MS = 55.0;
    private static final double OVERRIDE_MAX_THROUGHPUT = 4_321.0;
    private static final int OVERRIDE_RETRY_COUNT = 7;
    private static final double OVERRIDE_RECOVERY_MS = 9_000.0;

    private final GraphBuilder graphBuilder = new GraphBuilder();
    private final TopologicalSorter sorter = new TopologicalSorter();
    private final GraphMetricsCalculator metrics = new GraphMetricsCalculator();
    private final SimulationParameterRegistry registry = new SimulationParameterRegistry();
    private final DagCompiler dagCompiler = new DagCompiler(new GraphEnrichmentPipeline(
            new NodeEnricher(registry), new GraphMetadataGenerator(metrics)));

    /** Keeps the timed result alive so the call cannot be read as dead code. */
    private long sink;

    @Test
    @DisplayName("the maximum topology compiles inside the 20 ms p99 budget")
    void maximumTopologyCompilesInsideTheP99Budget() {
        Topology topology = maximumTopology();
        assertEquals(MAX_NODES, topology.nodeCount(), "the fixture must sit at the node limit");
        assertEquals(MAX_EDGES, topology.edgeCount(), "the fixture must sit at the edge limit");

        InternalGraph graph = prepared(topology);
        CompiledGraph compiled = dagCompiler.compile(graph);
        assertEquals(MAX_NODES, compiled.nodeCount());
        assertEquals(MAX_EDGES, compiled.edgeCount());

        long[] nanos = times(graph);
        printRow(topology, nanos);
        assertTrue(percentileMs(nanos, 0.99) < P99_BUDGET_MS,
                () -> String.format(Locale.ROOT, "p99 %.2f ms exceeds the %.0f ms budget",
                        percentileMs(nanos, 0.99), P99_BUDGET_MS));
    }

    @Test
    @DisplayName("every node type has declared capacity and latency, on the registry and on the compiled node")
    void everyNodeTypeCarriesDeclaredCapacityAndLatency() {
        // The direct check, over the enum rather than over the registry's own key
        // set: a type with no entry at all is invisible to any assertion that only
        // walks what is declared (the existing everyRegistryKeyIsRoutable test
        // passes vacuously for a missing type).
        for (NodeType type : NodeType.values()) {
            SimulationParameters parameters = registry.getParameters(type);
            assertFalse(parameters.getCapacity().isEmpty(),
                    type.getValue() + " has no registry capacity -- the simulator would silently floor it");
            assertFalse(parameters.getLatency().isEmpty(),
                    type.getValue() + " has no registry latency -- the simulator would silently floor it");
        }

        CompiledGraph compiled = dagCompiler.compile(prepared(maximumTopology()));
        Set<NodeType> present = compiled.getNodes().stream()
                .map(CompiledNode::getType)
                .collect(Collectors.toCollection(() -> EnumSet.noneOf(NodeType.class)));
        assertEquals(EnumSet.allOf(NodeType.class), present,
                "the fixture must exercise every node type or a gap could hide");

        for (CompiledNode node : compiled.getNodes()) {
            assertFalse(node.getCapacity().isEmpty(),
                    node.getId() + " (" + node.getType().getValue() + ") compiled with no capacity");
            assertFalse(node.getLatencyProfile().isEmpty(),
                    node.getId() + " (" + node.getType().getValue() + ") compiled with no latency profile");
        }
    }

    @Test
    @DisplayName("every override reaches its declared slot and recoveryTimeMs its own field")
    void overridesAreRoutedNotSilentlyDefaulted() {
        CompiledGraph compiled = dagCompiler.compile(prepared(maximumTopology()));

        for (CompiledNode node : compiled.getNodes()) {
            assertEquals(OVERRIDE_RPS, node.getCapacity().get("requestsPerSecond"),
                    node.getId() + ": a requestsPerSecond override must reach capacity");
            assertEquals(OVERRIDE_P99_MS, node.getLatencyProfile().get("p99Ms"),
                    node.getId() + ": a p99Ms override must reach latency");
            assertEquals(OVERRIDE_MAX_THROUGHPUT, node.getThroughput().get("maxThroughputRps"),
                    node.getId() + ": a maxThroughputRps override must reach throughput");
            @SuppressWarnings("unchecked")
            Map<String, Object> properties =
                    (Map<String, Object>) node.getSimulationMetadata().get("properties");
            assertEquals(OVERRIDE_RETRY_COUNT, ((Number) properties.get("retryCount")).intValue(),
                    node.getId() + ": a properties override must keep its value");
            assertEquals((long) OVERRIDE_RECOVERY_MS, node.getRecoveryTimeMs(),
                    node.getId() + ": recoveryTimeMs must reach its field, not a bag entry");

            for (String key : List.of("requestsPerSecond", "p99Ms", "maxThroughputRps", "recoveryTimeMs")) {
                assertFalse(properties.containsKey(key),
                        node.getId() + ": " + key + " was left in properties instead of being routed");
            }
        }
    }

    @Test
    @DisplayName("an unknown node type is a compile error, never a defaulted node")
    void unknownNodeTypeFailsCompilationInsteadOfDefaulting() {
        Topology topology = new Topology(
                List.of(
                        TestTopologies.node("api", "service", "API"),
                        TestTopologies.node("typo", "quantum_flux_capacitor", "Typo")),
                List.of(TestTopologies.edge("e1", "api", "typo")));

        CompilationException error = assertThrows(CompilationException.class,
                () -> dagCompiler.compile(prepared(topology)));

        assertTrue(error.getMessage().contains("typo"),
                () -> "the error must name the node, got: " + error.getMessage());
        assertTrue(error.getMessage().contains("quantum_flux_capacitor"),
                () -> "the error must name the offending type, got: " + error.getMessage());
    }

    // ------------------------------------------------------------------ the shape

    /**
     * The legal maximum: 500 nodes, 2 000 edges, every node type, every routing slot.
     *
     * <p>Types cycle through {@link NodeType#values()} so each appears 35-36 times.
     * Edges only point from a lower index to a higher one -- the chain first, then
     * skip edges of increasing length -- so the graph is acyclic by construction and
     * the builder rejects none of them.
     */
    private static Topology maximumTopology() {
        NodeType[] types = NodeType.values();
        List<CanvasNode> nodes = new ArrayList<>(MAX_NODES);
        for (int i = 0; i < MAX_NODES; i++) {
            NodeType type = types[i % types.length];
            nodes.add(TestTopologies.node("n" + i, type.getValue(), "N" + i, nodeConfig()));
        }

        List<CanvasEdge> edges = new ArrayList<>(MAX_EDGES);
        for (int i = 1; i < MAX_NODES; i++) {
            edges.add(TestTopologies.edge("e" + i, "n" + (i - 1), "n" + i));
        }
        for (int gap = 2; edges.size() < MAX_EDGES; gap++) {
            for (int i = 0; i + gap < MAX_NODES && edges.size() < MAX_EDGES; i++) {
                edges.add(TestTopologies.edge("x" + edges.size(), "n" + i, "n" + (i + gap)));
            }
        }
        return new Topology(nodes, edges);
    }

    /**
     * One override per slot plus the recovery time.
     *
     * <p>All keys are routable, so the enricher stays silent: this entry measures the
     * compile, and the config <em>byte</em> budget is a validation concern already
     * measured in {@code docs/BENCHMARKS.md} 14. What matters here is that each slot's
     * branch is taken on every node.
     */
    private static Map<String, Object> nodeConfig() {
        Map<String, Object> config = new LinkedHashMap<>();
        config.put("requestsPerSecond", OVERRIDE_RPS);
        config.put("p99Ms", OVERRIDE_P99_MS);
        config.put("maxThroughputRps", OVERRIDE_MAX_THROUGHPUT);
        config.put("retryCount", OVERRIDE_RETRY_COUNT);
        config.put("recoveryTimeMs", OVERRIDE_RECOVERY_MS);
        return config;
    }

    /** The production path up to the compile stage: build, sort, measure. */
    private InternalGraph prepared(Topology topology) {
        InternalGraph graph = graphBuilder.build(topology);
        graph.setTopologicalOrder(sorter.sort(graph));
        graph.setNodeMetrics(metrics.calculate(graph));
        return graph;
    }

    // ------------------------------------------------------------- the measurement

    private long[] times(InternalGraph graph) {
        for (int i = 0; i < WARMUP_RUNS; i++) {
            sink += compile(graph);
        }
        long[] nanos = new long[MEASURED_RUNS];
        for (int i = 0; i < MEASURED_RUNS; i++) {
            long start = System.nanoTime();
            sink += compile(graph);
            nanos[i] = System.nanoTime() - start;
        }
        return nanos;
    }

    private int compile(InternalGraph graph) {
        CompiledGraph compiled = dagCompiler.compile(graph);
        return compiled.nodeCount() + compiled.edgeCount();
    }

    /** Nearest-rank percentile, matching the {@code Distribution} the platform reports. */
    private static double percentileMs(long[] nanos, double percentile) {
        long[] sorted = nanos.clone();
        Arrays.sort(sorted);
        int rank = (int) Math.ceil(percentile * sorted.length);
        return sorted[Math.max(0, rank - 1)] / 1_000_000.0;
    }

    // -------------------------------------------------------------------- the table

    private static boolean headerPrinted;

    private static void printRow(Topology topology, long[] nanos) {
        if (!headerPrinted) {
            System.out.printf(Locale.ROOT,
                    "%n DAG compilation, %d timed compiles after %d warmup (milliseconds)%n",
                    MEASURED_RUNS, WARMUP_RUNS);
            System.out.printf(Locale.ROOT,
                    " %-15s %5s %5s %9s %9s %9s %9s%n",
                    "topology", "nodes", "edges", "p50", "p95", "p99", "max");
            headerPrinted = true;
        }
        System.out.printf(Locale.ROOT,
                " %-15s %5d %5d %9.3f %9.3f %9.3f %9.3f%n",
                "maximum legal", topology.nodeCount(), topology.edgeCount(),
                percentileMs(nanos, 0.50), percentileMs(nanos, 0.95),
                percentileMs(nanos, 0.99), Arrays.stream(nanos).max().orElse(0) / 1_000_000.0);
    }
}
