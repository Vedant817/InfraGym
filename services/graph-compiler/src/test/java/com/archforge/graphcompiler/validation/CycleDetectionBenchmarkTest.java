package com.archforge.graphcompiler.validation;

import com.archforge.contracts.canvas.CanvasEdge;
import com.archforge.contracts.canvas.CanvasNode;
import com.archforge.contracts.canvas.Topology;
import com.archforge.graphcompiler.support.TestTopologies;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Cycle detection: bounded cost at the legal limits and completeness against full
 * enumeration.
 *
 * <h2>Why this exists</h2>
 * The research matrix ({@code docs/FEATURE_RESEARCH.md} 2.2) records the detector as
 * KEEP on the argument that a bounded, canonical list is what a user needs -- but the
 * class's contract claimed it "finds every elementary cycle", and the matrix's plan
 * asks whether the reported set is the complete set whenever the cap allows it. The
 * first measurement answered that: the old global-visited DFS missed distinct cycles on
 * 83 of the 454 small graphs whose complete set fits under the cap (196 cycles), so the
 * enumeration was replaced by Johnson's algorithm. This test now guards the
 * replacement, and the numbers live in {@code docs/BENCHMARKS.md} 15.
 *
 * <h2>What is measured</h2>
 * <ul>
 *   <li><b>dense worst case</b> -- 30 nodes, 79 edges, cyclomatic number 50. The report
 *       must stop at {@link CycleDetector#MAX_REPORTED_CYCLES} instead of enumerating
 *       the (astronomical) complete set, and every reported cycle must be a real one.</li>
 *   <li><b>the 500-node limit</b> -- a chain (no cycle), a 2 000-edge forward DAG and a
 *       500-node graph with cycles, each warmed up and timed; p99 against the 50 ms
 *       budget the matrix sets.</li>
 *   <li><b>completeness</b> -- small random graphs where an exhaustive enumeration can
 *       compute the complete elementary-cycle set, compared with what the detector
 *       reports: every reported cycle must be in the complete set, and if the complete
 *       set fits under the cap the detector must have reported all of it.</li>
 * </ul>
 *
 * <p>Wall time, nearest-rank percentiles: the budget is a wall-clock service target.
 */
class CycleDetectionBenchmarkTest {

    private static final int MAX_NODES = 500;
    private static final int MAX_EDGES = 2_000;

    /** The research matrix's criterion for this entry. */
    private static final double P99_BUDGET_MS = 50.0;

    private static final int WARMUP_RUNS = 50;
    private static final int MEASURED_RUNS = 500;

    private final CycleDetector detector = new CycleDetector();

    @Test
    @DisplayName("the dense worst case stops at the cap with only real cycles")
    void denseWorstCaseStopsAtTheCap() {
        Topology dense = denseGraph(30, 50);
        assertEquals(30, dense.nodeCount());
        assertEquals(79, dense.edgeCount(), "30 nodes with cyclomatic number 50 -> 79 edges");

        List<List<String>> cycles = detector.detectCycles(dense);

        assertEquals(CycleDetector.MAX_REPORTED_CYCLES, cycles.size(),
                "the bounded search must stop at the cap on a dense graph");
        assertDistinctCanonical(cycles);
        assertEveryCycleIsReal(dense, cycles);

        long[] nanos = times(dense);
        printRow("dense, cyclomatic 50", dense, cycles.size(), nanos);
        double p99 = percentileMs(nanos, 0.99);
        assertTrue(p99 < P99_BUDGET_MS,
                () -> String.format(Locale.ROOT, "dense: p99 %.2f ms exceeds the %.0f ms budget",
                        p99, P99_BUDGET_MS));
    }

    @Test
    @DisplayName("500-node shapes stay inside the 50 ms p99 budget")
    void fiveHundredNodeShapesStayUnderTheP99Budget() {
        record Shape(String name, Topology topology) {
        }
        List<Shape> shapes = List.of(
                new Shape("chain", TestTopologies.chain(MAX_NODES)),
                new Shape("forward DAG, 2 000 edges", forwardDag(MAX_NODES, MAX_EDGES)),
                new Shape("cyclic blocks", cyclicBlocks(MAX_NODES)));

        for (Shape shape : shapes) {
            long[] nanos = times(shape.topology());
            int reported = detector.detectCycles(shape.topology()).size();
            printRow(shape.name(), shape.topology(), reported, nanos);
            double p99 = percentileMs(nanos, 0.99);
            assertTrue(p99 < P99_BUDGET_MS,
                    () -> String.format(Locale.ROOT, "%s: p99 %.2f ms exceeds the %.0f ms budget",
                            shape.name(), p99, P99_BUDGET_MS));
        }
    }

    @Test
    @DisplayName("small graphs report every distinct cycle up to the cap")
    void smallGraphsAreCompleteUpToTheCap() {
        Random random = new Random(20261211L);
        int graphs = 0;
        int capped = 0;
        int incomplete = 0;
        int missedTotal = 0;
        List<String> counterexamples = new ArrayList<>();

        for (int n = 2; n <= 7; n++) {
            for (double density : new double[]{0.2, 0.35, 0.5, 0.75}) {
                for (int sample = 0; sample < 25; sample++) {
                    Topology topology = randomGraph(n, density, random);
                    Set<List<String>> complete = completeElementaryCycles(topology);
                    List<List<String>> reported = detector.detectCycles(topology);
                    Set<List<String>> reportedSet = canonicalSet(reported);

                    graphs++;
                    Set<List<String>> reportedOnly = new HashSet<>(reportedSet);
                    reportedOnly.removeAll(complete);
                    assertTrue(reportedOnly.isEmpty(),
                            () -> "reported cycles that do not exist: " + reportedOnly
                                    + " for edges " + topology.getEdges());

                    if (complete.size() > CycleDetector.MAX_REPORTED_CYCLES) {
                        capped++;
                        continue;
                    }
                    Set<List<String>> missed = new HashSet<>(complete);
                    missed.removeAll(reportedSet);
                    if (!missed.isEmpty()) {
                        incomplete++;
                        missedTotal += missed.size();
                        if (counterexamples.size() < 5) {
                            counterexamples.add(n + " nodes, density " + density
                                    + ": complete " + complete.size() + ", reported "
                                    + reportedSet.size() + ", missed " + missed);
                        }
                    }
                }
            }
        }

        System.out.printf(Locale.ROOT,
                "%n cycle completeness: %d graphs, %d under the cap, %d incomplete, %d missed cycles%n",
                graphs, graphs - capped, incomplete, missedTotal);
        counterexamples.forEach(example -> System.out.printf(Locale.ROOT, "  %s%n", example));
        assertEquals(0, incomplete,
                "the detector missed distinct cycles when the complete set fits under the cap");
    }

    // ------------------------------------------------------------------ the shapes

    /**
     * A strongly connected graph with {@code nodes} nodes and (as an undirected graph)
     * cyclomatic number {@code cyclomatic}: a Hamiltonian ring plus extra chords.
     */
    private static Topology denseGraph(int nodes, int cyclomatic) {
        List<CanvasNode> canvasNodes = new ArrayList<>(nodes);
        for (int i = 0; i < nodes; i++) {
            canvasNodes.add(TestTopologies.node("n" + i, "service", "N" + i));
        }
        List<CanvasEdge> edges = new ArrayList<>();
        Set<Long> seen = new HashSet<>();
        for (int i = 0; i < nodes; i++) {
            addEdge(edges, seen, i, (i + 1) % nodes);
        }
        Random random = new Random(42);
        int wanted = nodes + cyclomatic - 1;
        while (edges.size() < wanted) {
            addEdge(edges, seen, random.nextInt(nodes), random.nextInt(nodes));
        }
        return new Topology(canvasNodes, edges);
    }

    private static void addEdge(List<CanvasEdge> edges, Set<Long> seen, int from, int to) {
        if (from == to) {
            return;
        }
        long key = (long) from * 1_000 + to;
        if (seen.add(key)) {
            edges.add(TestTopologies.edge("e" + edges.size(), "n" + from, "n" + to));
        }
    }

    /** 500 nodes, exactly {@code edges} forward edges: a DAG at the edge cap. */
    private static Topology forwardDag(int nodes, int edges) {
        List<CanvasNode> canvasNodes = new ArrayList<>(nodes);
        for (int i = 0; i < nodes; i++) {
            canvasNodes.add(TestTopologies.node("n" + i, "service", "N" + i));
        }
        List<CanvasEdge> canvasEdges = new ArrayList<>(edges);
        Map<Long, Boolean> seen = new HashMap<>();
        for (int i = 1; i < nodes && canvasEdges.size() < edges; i++) {
            canvasEdges.add(TestTopologies.edge("e" + canvasEdges.size(), "n" + (i - 1), "n" + i));
        }
        for (int gap = 2; canvasEdges.size() < edges; gap++) {
            for (int i = 0; i + gap < nodes && canvasEdges.size() < edges; i++) {
                if (seen.put((long) i * nodes + (i + gap), Boolean.TRUE) == null) {
                    canvasEdges.add(TestTopologies.edge("e" + canvasEdges.size(), "n" + i, "n" + (i + gap)));
                }
            }
        }
        return new Topology(canvasNodes, canvasEdges);
    }

    /** 500 nodes, a chain with a back edge every 25 nodes: cycles, but bounded. */
    private static Topology cyclicBlocks(int nodes) {
        List<CanvasNode> canvasNodes = new ArrayList<>(nodes);
        for (int i = 0; i < nodes; i++) {
            canvasNodes.add(TestTopologies.node("n" + i, "service", "N" + i));
        }
        List<CanvasEdge> edges = new ArrayList<>();
        for (int i = 1; i < nodes; i++) {
            edges.add(TestTopologies.edge("e" + i, "n" + (i - 1), "n" + i));
        }
        for (int i = 25; i < nodes; i += 25) {
            edges.add(TestTopologies.edge("back" + i, "n" + i, "n" + (i - 25)));
            edges.add(TestTopologies.edge("skip" + i, "n" + (i - 20), "n" + (i - 5)));
        }
        return new Topology(canvasNodes, edges);
    }

    private static Topology randomGraph(int nodes, double density, Random random) {
        List<CanvasNode> canvasNodes = new ArrayList<>(nodes);
        for (int i = 0; i < nodes; i++) {
            canvasNodes.add(TestTopologies.node("n" + i, "service", "N" + i));
        }
        List<CanvasEdge> edges = new ArrayList<>();
        for (int from = 0; from < nodes; from++) {
            for (int to = 0; to < nodes; to++) {
                if (from != to && random.nextDouble() < density) {
                    edges.add(TestTopologies.edge("e" + from + "-" + to, "n" + from, "n" + to));
                }
            }
        }
        return new Topology(canvasNodes, edges);
    }

    // ------------------------------------------------------------- completeness

    /**
     * Every elementary directed cycle exactly once, by exhaustive DFS from each cycle's
     * smallest node. This is the set Johnson's algorithm produces; the graph sizes here
     * are chosen small enough that the exhaustive form is the more obviously correct
     * reference.
     */
    private static Set<List<String>> completeElementaryCycles(Topology topology) {
        Map<String, List<String>> adjacency = adjacency(topology);
        Set<List<String>> cycles = new HashSet<>();
        for (String start : adjacency.keySet()) {
            List<String> path = new ArrayList<>();
            path.add(start);
            Set<String> onPath = new HashSet<>();
            onPath.add(start);
            enumerate(start, start, adjacency, path, onPath, cycles);
        }
        return cycles;
    }

    private static void enumerate(String start, String node, Map<String, List<String>> adjacency,
                                  List<String> path, Set<String> onPath, Set<List<String>> cycles) {
        for (String next : adjacency.getOrDefault(node, List.of())) {
            if (next.equals(start)) {
                cycles.add(canonical(path));
            } else if (next.compareTo(start) > 0 && onPath.add(next)) {
                path.add(next);
                enumerate(start, next, adjacency, path, onPath, cycles);
                path.removeLast();
                onPath.remove(next);
            }
        }
    }

    private static Map<String, List<String>> adjacency(Topology topology) {
        Map<String, List<String>> adjacency = new LinkedHashMap<>();
        for (CanvasNode node : topology.getNodes()) {
            adjacency.computeIfAbsent(node.getId(), ignored -> new ArrayList<>());
        }
        for (CanvasEdge edge : topology.getEdges()) {
            if (!edge.getSource().equals(edge.getTarget())) {
                adjacency.computeIfAbsent(edge.getSource(), ignored -> new ArrayList<>())
                        .add(edge.getTarget());
            }
        }
        adjacency.values().forEach(java.util.Collections::sort);
        return adjacency;
    }

    private static Set<List<String>> canonicalSet(List<List<String>> cycles) {
        Set<List<String>> set = new HashSet<>();
        for (List<String> cycle : cycles) {
            set.add(canonical(cycle.subList(0, cycle.size() - 1)));
        }
        return set;
    }

    /** Rotates a cycle to start at its smallest member (the detector's own rule). */
    private static List<String> canonical(List<String> cycle) {
        List<String> best = null;
        for (int offset = 0; offset < cycle.size(); offset++) {
            List<String> rotated = new ArrayList<>(cycle.size());
            for (int i = 0; i < cycle.size(); i++) {
                rotated.add(cycle.get((offset + i) % cycle.size()));
            }
            if (best == null || rotated.toString().compareTo(best.toString()) < 0) {
                best = rotated;
            }
        }
        return best;
    }

    // ------------------------------------------------------------------ checks

    private static void assertDistinctCanonical(List<List<String>> cycles) {
        Set<List<String>> seen = new HashSet<>();
        for (List<String> cycle : cycles) {
            assertTrue(seen.add(canonical(cycle.subList(0, cycle.size() - 1))),
                    "cycle reported more than once: " + cycle);
        }
    }

    private static void assertEveryCycleIsReal(Topology topology, List<List<String>> cycles) {
        Set<String> edges = new HashSet<>();
        for (CanvasEdge edge : topology.getEdges()) {
            edges.add(edge.getSource() + "\u0000" + edge.getTarget());
        }
        for (List<String> cycle : cycles) {
            for (int i = 0; i + 1 < cycle.size(); i++) {
                assertTrue(edges.contains(cycle.get(i) + "\u0000" + cycle.get(i + 1)),
                        "reported a cycle over a non-existent edge: " + cycle);
            }
            assertEquals(cycle.get(0), cycle.get(cycle.size() - 1),
                    "a reported cycle must close: " + cycle);
        }
    }

    // ------------------------------------------------------------- the measurement

    private long[] times(Topology topology) {
        for (int i = 0; i < WARMUP_RUNS; i++) {
            detector.detectCycles(topology);
        }
        long[] nanos = new long[MEASURED_RUNS];
        for (int i = 0; i < MEASURED_RUNS; i++) {
            long start = System.nanoTime();
            detector.detectCycles(topology);
            nanos[i] = System.nanoTime() - start;
        }
        return nanos;
    }

    private static double percentileMs(long[] nanos, double percentile) {
        long[] sorted = nanos.clone();
        Arrays.sort(sorted);
        int rank = (int) Math.ceil(percentile * sorted.length);
        return sorted[Math.max(0, rank - 1)] / 1_000_000.0;
    }

    private static boolean headerPrinted;

    private static void printRow(String shape, Topology topology, int reported, long[] nanos) {
        if (!headerPrinted) {
            System.out.printf(Locale.ROOT,
                    "%n cycle detection, %d timed runs after %d warmup (milliseconds)%n",
                    MEASURED_RUNS, WARMUP_RUNS);
            System.out.printf(Locale.ROOT, " %-24s %5s %5s %8s %9s %9s %9s %9s%n",
                    "shape", "nodes", "edges", "reported", "p50", "p95", "p99", "max");
            headerPrinted = true;
        }
        System.out.printf(Locale.ROOT, " %-24s %5d %5d %8d %9.3f %9.3f %9.3f %9.3f%n",
                shape, topology.nodeCount(), topology.edgeCount(), reported,
                percentileMs(nanos, 0.50), percentileMs(nanos, 0.95),
                percentileMs(nanos, 0.99), Arrays.stream(nanos).max().orElse(0) / 1_000_000.0);
    }
}
