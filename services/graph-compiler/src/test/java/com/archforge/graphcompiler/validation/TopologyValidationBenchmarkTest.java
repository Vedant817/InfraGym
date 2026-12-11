package com.archforge.graphcompiler.validation;

import com.archforge.contracts.canvas.CanvasEdge;
import com.archforge.contracts.canvas.CanvasNode;
import com.archforge.contracts.canvas.Topology;
import com.archforge.graphcompiler.exception.ValidationException;
import com.archforge.graphcompiler.support.TestTopologies;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Validation cost at the legal limits, and finding uniqueness on pathological shapes.
 *
 * <h2>Why this exists</h2>
 * The research matrix ({@code docs/FEATURE_RESEARCH.md} 2.1) records the multi-stage
 * validator as KEEP on the argument that limits, ordering and one-round-trip reporting
 * are deliberately specified -- but it had no numbers. The open questions are whether a
 * topology exactly at the documented limits (500 nodes, 2 000 edges, the per-node config
 * budget) still validates inside the 50 ms p99 budget, and whether collecting every
 * finding instead of failing fast can ever emit the same finding twice.
 *
 * <h2>What is measured</h2>
 * The real {@link TopologyValidator} with every production validator, over three shapes:
 * <ul>
 *   <li><b>maximum legal</b> -- 500 nodes and exactly 2 000 edges, every node carrying a
 *       config at the per-node budget. The edges only ever point forward (a DAG by
 *       construction) and the graph contains a deliberate dead subsystem: 100 nodes
 *       connected to each other but not reachable from the only entry point. That makes
 *       the run produce a hundred distinct warnings, which is the case where a
 *       de-duplication defect would show.</li>
 *   <li><b>long chain</b> -- 500 nodes in one path, the deepest legal shape for the
 *       recursive parts of the validators.</li>
 *   <li><b>fully connected</b> -- 45 nodes with every ordered pair as an edge (1 980
 *       edges), the densest topology that fits under the edge cap. It is cyclic by
 *       construction, so validation ends in a rejection; the measurement is how fast the
 *       bounded cycle report gets there.</li>
 * </ul>
 *
 * <p>Each shape is warmed up for {@link #WARMUP_RUNS} validations and then timed over
 * {@link #MEASURED_RUNS} runs; percentiles are nearest-rank over the sorted nanosecond
 * times. Wall time, not CPU time: validation is single-threaded and the budget is a
 * wall-clock service target.
 *
 * <h2>What the benchmark found</h2>
 * Every shape is far inside the budget and no finding is ever repeated -- the table and
 * the reading live in {@code docs/BENCHMARKS.md} 14. The test pins the two halves of the
 * criterion: the maximum legal topology's p99 stays under 50 ms, and every shape's
 * findings are distinct by (field, code, message).
 */
class TopologyValidationBenchmarkTest {

    private static final int MAX_NODES = 500;
    private static final int MAX_EDGES = 2_000;
    private static final int MAX_CONFIG_BYTES = 4096;

    /** Nodes 0..SEAM-1 form the reachable design; SEAM..MAX_NODES-1 the dead subsystem. */
    private static final int SEAM = 400;

    /** Warmup long enough for C2 to compile the validators before any sample is kept. */
    private static final int WARMUP_RUNS = 200;
    private static final int MEASURED_RUNS = 1_000;

    /** The research matrix's criterion for this entry. */
    private static final double P99_BUDGET_MS = 50.0;

    /** A hang guard for the dense shape, not a performance target: it is a rejection path. */
    private static final double DENSE_P99_GUARD_MS = 1_000.0;

    private final TopologyValidator validator = new TopologyValidator(
            new SchemaValidator(MAX_NODES, MAX_EDGES, MAX_CONFIG_BYTES),
            new NodeTypeValidator(),
            new EdgeValidator(),
            new CycleDetector(),
            new OrphanNodeDetector(),
            new SemanticValidator());

    @Test
    @DisplayName("the maximum legal topology validates inside the 50 ms p99 budget")
    void maximumLegalTopologyStaysUnderTheP99Budget() {
        Topology topology = maximumLegal();
        assertEquals(MAX_NODES, topology.nodeCount(), "the fixture must sit at the node limit");
        assertEquals(MAX_EDGES, topology.edgeCount(), "the fixture must sit at the edge limit");

        ValidationResult result = validator.validate(topology);

        assertFalse(result.hasErrors(), "the maximum legal topology must be accepted: "
                + result.getErrorMessages());
        assertEquals(100, result.getFindings().stream()
                        .filter(finding -> "UNREACHABLE_NODE".equals(finding.getCode())).count(),
                "the dead subsystem must be reported once per node -- that is the finding volume");
        assertNoDuplicateFindings(result.getFindings());

        long[] nanos = times(topology);
        printRow("maximum legal", topology, result.getFindings().size(), nanos);
        assertTrue(percentileMs(nanos, 0.99) < P99_BUDGET_MS,
                () -> String.format(Locale.ROOT, "p99 %.2f ms exceeds the %.0f ms budget",
                        percentileMs(nanos, 0.99), P99_BUDGET_MS));
    }

    @Test
    @DisplayName("pathological shapes terminate and never repeat a finding")
    void pathologicalShapesTerminateAndReportUniqueFindings() {
        Topology chain = TestTopologies.chain(MAX_NODES);
        ValidationResult chainResult = validator.validate(chain);
        assertFalse(chainResult.hasErrors(), "a 500-node chain is a legal topology: "
                + chainResult.getErrorMessages());
        assertNoDuplicateFindings(chainResult.getFindings());

        long[] chainNanos = times(chain);
        printRow("long chain", chain, chainResult.getFindings().size(), chainNanos);
        assertTrue(percentileMs(chainNanos, 0.99) < P99_BUDGET_MS,
                () -> String.format(Locale.ROOT, "chain p99 %.2f ms exceeds the %.0f ms budget",
                        percentileMs(chainNanos, 0.99), P99_BUDGET_MS));

        Topology dense = fullyConnected(45);
        assertEquals(45 * 44, dense.edgeCount(), "every ordered pair, once");
        ValidationException rejection = assertThrows(ValidationException.class,
                () -> validator.validate(dense));
        List<ValidationException.ValidationFinding> denseFindings = rejection.blockingFindings();
        assertEquals(CycleDetector.MAX_REPORTED_CYCLES, denseFindings.size(),
                "the dense shape must stop at the report cap instead of enumerating every cycle");
        assertTrue(denseFindings.stream().allMatch(finding -> "CYCLE_DETECTED".equals(finding.code())),
                () -> "only cycle findings expected, got " + denseFindings);
        assertNoDuplicateBlockingFindings(denseFindings);

        // The rejection logs one INFO line per run; a thousand of them would bury the
        // build output, so the measurement runs with that logger muted.
        long[] denseNanos = quietly(() -> times(dense));
        printRow("fully connected", dense, denseFindings.size(), denseNanos);
        assertTrue(percentileMs(denseNanos, 0.99) < DENSE_P99_GUARD_MS,
                "the bounded cycle search must not hang on the dense shape");
    }

    // ------------------------------------------------------------------ the shapes

    /**
     * 500 nodes / 2 000 edges / max config, with a dead subsystem.
     *
     * <p>Edges only point from a lower index to a higher one, so the graph is acyclic by
     * construction and the only findings are the semantic warnings. The seam between the
     * two segments has no edge across it, which is what leaves nodes
     * {@code n400..n499} unreachable from the load balancer at {@code n0}.
     */
    private static Topology maximumLegal() {
        List<CanvasNode> nodes = new ArrayList<>(MAX_NODES);
        for (int i = 0; i < MAX_NODES; i++) {
            String type = i == 0 ? "load_balancer"
                    : i == SEAM - 1 ? "database"
                    : i == MAX_NODES - 1 ? "cache"
                    : "service";
            nodes.add(TestTopologies.node("n" + i, type, "N" + i, configAtBudget()));
        }

        List<CanvasEdge> edges = new ArrayList<>(MAX_EDGES);
        for (int i = 1; i < MAX_NODES; i++) {
            if (segmentOf(i - 1) == segmentOf(i)) {
                edges.add(TestTopologies.edge("e" + i, "n" + (i - 1), "n" + i));
            }
        }
        for (int gap = 2; edges.size() < MAX_EDGES; gap++) {
            for (int i = 0; i + gap < MAX_NODES && edges.size() < MAX_EDGES; i++) {
                if (segmentOf(i) == segmentOf(i + gap)) {
                    edges.add(TestTopologies.edge("x" + edges.size(), "n" + i, "n" + (i + gap)));
                }
            }
        }
        return new Topology(nodes, edges);
    }

    private static int segmentOf(int index) {
        return index < SEAM ? 0 : 1;
    }

    /**
     * A config exactly at the documented entry budget (32 entries) and under the byte
     * budget (3 840 characters), so the fixture tests the maximum legal payload rather
     * than an accidentally rejected one.
     */
    private static Map<String, Object> configAtBudget() {
        Map<String, Object> config = new LinkedHashMap<>();
        for (int i = 0; i < 32; i++) {
            config.put("setting" + i, "v".repeat(120));
        }
        return config;
    }

    /** Every ordered pair of {@code n} nodes: the densest topology the edge cap allows. */
    private static Topology fullyConnected(int n) {
        List<CanvasNode> nodes = new ArrayList<>(n);
        for (int i = 0; i < n; i++) {
            String type = i == 0 ? "load_balancer" : i == n - 1 ? "database" : "service";
            nodes.add(TestTopologies.node("n" + i, type, "N" + i));
        }
        List<CanvasEdge> edges = new ArrayList<>(n * (n - 1));
        for (int i = 0; i < n; i++) {
            for (int j = 0; j < n; j++) {
                if (i != j) {
                    edges.add(TestTopologies.edge("e" + i + "-" + j, "n" + i, "n" + j));
                }
            }
        }
        return new Topology(nodes, edges);
    }

    // ------------------------------------------------------------- the measurement

    /** Warmup, then one timed validation per sample; a rejection is part of the cost. */
    private long[] times(Topology topology) {
        for (int i = 0; i < WARMUP_RUNS; i++) {
            invoke(topology);
        }
        long[] nanos = new long[MEASURED_RUNS];
        for (int i = 0; i < MEASURED_RUNS; i++) {
            long start = System.nanoTime();
            invoke(topology);
            nanos[i] = System.nanoTime() - start;
        }
        return nanos;
    }

    private void invoke(Topology topology) {
        try {
            validator.validate(topology);
        } catch (ValidationException expected) {
            // The dense shape is cyclic by construction; how fast it is rejected is the
            // measurement, so the exception is the expected outcome, not a failure.
        }
    }

    /** Nearest-rank percentile, matching the {@code Distribution} the platform reports. */
    private static double percentileMs(long[] nanos, double percentile) {
        long[] sorted = nanos.clone();
        Arrays.sort(sorted);
        int rank = (int) Math.ceil(percentile * sorted.length);
        return sorted[Math.max(0, rank - 1)] / 1_000_000.0;
    }

    private static void assertNoDuplicateFindings(List<ValidationError> findings) {
        Set<String> seen = new HashSet<>();
        for (ValidationError finding : findings) {
            String key = finding.getField() + "\u0000" + finding.getCode()
                    + "\u0000" + finding.getMessage();
            assertTrue(seen.add(key), "finding reported more than once: " + key);
        }
    }

    private static void assertNoDuplicateBlockingFindings(
            List<ValidationException.ValidationFinding> findings) {
        Set<String> seen = new HashSet<>();
        for (ValidationException.ValidationFinding finding : findings) {
            String key = finding.field() + "\u0000" + finding.code() + "\u0000" + finding.message();
            assertTrue(seen.add(key), "finding reported more than once: " + key);
        }
    }

    /** Mutes the validator's rejection log for the duration of a measurement. */
    private static <T> T quietly(Supplier<T> action) {
        org.slf4j.Logger logger = org.slf4j.LoggerFactory.getLogger(TopologyValidator.class);
        if (logger instanceof ch.qos.logback.classic.Logger logback) {
            ch.qos.logback.classic.Level previous = logback.getLevel();
            logback.setLevel(ch.qos.logback.classic.Level.WARN);
            try {
                return action.get();
            } finally {
                logback.setLevel(previous);
            }
        }
        return action.get();
    }

    // -------------------------------------------------------------------- the table

    private static boolean headerPrinted;

    private static void printRow(String shape, Topology topology, int findings, long[] nanos) {
        if (!headerPrinted) {
            System.out.printf(Locale.ROOT,
                    "%n topology validation, %d timed runs after %d warmup (milliseconds)%n",
                    MEASURED_RUNS, WARMUP_RUNS);
            System.out.printf(Locale.ROOT,
                    " %-17s %5s %5s %7s %9s %9s %9s %9s%n",
                    "shape", "nodes", "edges", "findings", "p50", "p95", "p99", "max");
            headerPrinted = true;
        }
        System.out.printf(Locale.ROOT,
                " %-17s %5d %5d %7d %9.3f %9.3f %9.3f %9.3f%n",
                shape, topology.nodeCount(), topology.edgeCount(), findings,
                percentileMs(nanos, 0.50), percentileMs(nanos, 0.95),
                percentileMs(nanos, 0.99), Arrays.stream(nanos).max().orElse(0) / 1_000_000.0);
    }
}
