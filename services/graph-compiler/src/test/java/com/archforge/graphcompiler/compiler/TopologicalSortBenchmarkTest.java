package com.archforge.graphcompiler.compiler;

import com.archforge.contracts.canvas.CanvasEdge;
import com.archforge.contracts.canvas.CanvasNode;
import com.archforge.contracts.canvas.Topology;
import com.archforge.graphcompiler.support.TestTopologies;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * Determinism and cost of {@link TopologicalSorter} at the 500-node limit.
 *
 * <h2>Why this exists</h2>
 * The research matrix ({@code docs/FEATURE_RESEARCH.md} 2.3) records the sorter as KEEP
 * on the argument that determinism is a product requirement -- the same design must
 * compile to the same DAG so the bottleneck report cannot move between runs -- and that
 * the cost is one priority queue. Neither half had a number. The criterion is
 * byte-identical order across runs and under 5 ms per sort at 500 nodes.
 *
 * <h2>What is measured</h2>
 * Three 500-node shapes, each rebuilt from scratch for every sample so no object or
 * identity hash survives from one run to the next:
 * <ul>
 *   <li><b>chain</b> -- one path, the deepest shape; the order is forced by the edges.</li>
 *   <li><b>fan-out</b> -- one root feeding 499 leaves; 499 nodes become ready at once, so
 *       the {@link java.util.PriorityQueue} tie-break is exercised on every poll rather
 *       than once per rank.</li>
 *   <li><b>random DAG</b> -- 500 nodes and 1 998 forward edges (the legal edge cap is
 *       2 000), seeded so the shape is the same in every JVM.</li>
 * </ul>
 *
 * <p><b>Determinism.</b> The node list and the edge list of each shape are shuffled with
 * a fresh seed and rebuilt 1 000 times; every order must equal the first one. The input
 * order reaches the sorter unchanged ({@link GraphBuilder} keeps a {@code LinkedHashMap}
 * of adjacency), so a sort that fell back to insertion or hash order would diverge here.
 * The plan's "separate JVMs" is honoured literally as well: three child JVMs per shape
 * run {@link OrderProbe} and their output is diffed against the parent's reference,
 * because hash iteration order can differ between JVM runs even when it cannot differ
 * within one.
 *
 * <p><b>Cost.</b> Each shape is warmed up for {@link #WARMUP_RUNS} sorts and then timed
 * over {@link #MEASURED_RUNS}; percentiles are nearest-rank over the sorted nanosecond
 * times, the same {@code Distribution} the platform reports. The graph is built once
 * outside the timed region: this entry is the sort, and build cost belongs to the
 * graph-construction measurement.
 *
 * <h2>What the benchmark found</h2>
 * Zero order mismatches across 3 000 reconstructions and nine fresh JVMs, and every
 * shape's p99 is far inside the 5 ms budget -- the table and the reading live in
 * {@code docs/BENCHMARKS.md} 16. The test pins both halves: a shape's order must not
 * depend on input order or JVM identity, and the 500-node sort must stay under budget.
 */
class TopologicalSortBenchmarkTest {

    private static final int NODES = 500;
    private static final int RANDOM_EDGES = 1_998;
    private static final long SHAPE_SEED = 20261211L;

    /** One shuffle-and-rebuild per determinism sample; the matrix asks for 1 000. */
    private static final int RECONSTRUCTIONS = 1_000;

    /** Fresh JVMs per shape, on top of the in-process reconstructions. */
    private static final int CHILD_JVM_RUNS = 3;

    private static final int WARMUP_RUNS = 200;
    private static final int MEASURED_RUNS = 1_000;

    /** The research matrix's criterion for this entry. */
    private static final double P99_BUDGET_MS = 5.0;

    private final GraphBuilder graphBuilder = new GraphBuilder();
    private final TopologicalSorter sorter = new TopologicalSorter();

    @Test
    @DisplayName("the order is independent of input order, object identity and JVM")
    void orderIsIndependentOfInputOrderAndJvm() throws IOException, InterruptedException {
        for (Shape shape : Shape.values()) {
            String reference = orderOf(shape);

            Random shuffler = new Random(SHAPE_SEED + shape.ordinal());
            for (int run = 0; run < RECONSTRUCTIONS; run++) {
                final int runIndex = run;
                String actual = orderOf(shuffled(topologyFor(shape), shuffler));
                assertEquals(reference, actual,
                        () -> shape + " run " + runIndex + " produced a different order; the sort is "
                                + "not independent of the input order");
            }

            for (int jvm = 0; jvm < CHILD_JVM_RUNS; jvm++) {
                final int jvmIndex = jvm;
                String child = orderInFreshJvm(shape);
                assertEquals(reference, child,
                        () -> shape + " child JVM " + jvmIndex + " produced a different order");
            }

            printDeterminismRow(shape);
        }
    }

    @Test
    @DisplayName("a 500-node chain sorts in dependency order")
    void chainIsExactlyThePath() {
        List<String> order = sorter.sort(graphBuilder.build(topologyFor(Shape.CHAIN)));

        List<String> expected = new ArrayList<>(NODES);
        for (int i = 0; i < NODES; i++) {
            expected.add("n" + i);
        }
        assertEquals(expected, order, "a chain has exactly one topological order");
    }

    @Test
    @DisplayName("499 simultaneous ready nodes are drained in id order")
    void fanOutTieBreakIsLexicographic() {
        List<String> order = sorter.sort(graphBuilder.build(topologyFor(Shape.FAN_OUT)));

        assertEquals("root", order.get(0), "the only source must come first");
        List<String> leaves = new ArrayList<>(order.subList(1, order.size()));
        List<String> sorted = new ArrayList<>(leaves);
        Collections.sort(sorted);
        assertEquals(sorted, leaves,
                "when 499 nodes are ready at once the priority queue must emit them in id order");
    }

    @Test
    @DisplayName("every shape stays under the 5 ms p99 budget at 500 nodes")
    void sortStaysUnderTheBudget() {
        for (Shape shape : Shape.values()) {
            InternalGraph graph = graphBuilder.build(topologyFor(shape));
            List<String> order = sorter.sort(graph);
            assertValidOrder(graph, order);

            long[] nanos = times(graph);
            printCostRow(shape, graph, nanos);
            assertTrue(percentileMs(nanos, 0.99) < P99_BUDGET_MS,
                    () -> String.format(Locale.ROOT, "%s p99 %.3f ms exceeds the %.0f ms budget",
                            shape, percentileMs(nanos, 0.99), P99_BUDGET_MS));
        }
    }

    // ------------------------------------------------------------------ the shapes

    enum Shape {
        CHAIN, FAN_OUT, RANDOM_DAG
    }

    static Topology topologyFor(Shape shape) {
        return switch (shape) {
            case CHAIN -> TestTopologies.chain(NODES);
            case FAN_OUT -> fanOut();
            case RANDOM_DAG -> randomDag();
        };
    }

    /** One root with every other node as a direct leaf: the widest possible ready set. */
    private static Topology fanOut() {
        List<CanvasNode> nodes = new ArrayList<>(NODES);
        nodes.add(TestTopologies.node("root", "load_balancer", "Root"));
        List<CanvasEdge> edges = new ArrayList<>(NODES - 1);
        for (int i = 0; i < NODES - 1; i++) {
            nodes.add(TestTopologies.node("leaf" + i, "service", "Leaf " + i));
            edges.add(TestTopologies.edge("e" + i, "root", "leaf" + i));
        }
        return new Topology(nodes, edges);
    }

    /**
     * 500 nodes, 1 998 edges, all pointing from a lower index to a higher one.
     *
     * <p>Forward-only by construction, so it is a DAG without filtering cycles; the
     * seeded {@link Random} makes the shape identical in the parent and every child JVM.
     */
    private static Topology randomDag() {
        Random random = new Random(SHAPE_SEED);
        List<CanvasNode> nodes = new ArrayList<>(NODES);
        for (int i = 0; i < NODES; i++) {
            nodes.add(TestTopologies.node("n" + i, i == 0 ? "load_balancer" : "service", "N" + i));
        }

        Set<Long> seen = new HashSet<>();
        List<CanvasEdge> edges = new ArrayList<>(RANDOM_EDGES);
        while (edges.size() < RANDOM_EDGES) {
            int source = random.nextInt(NODES - 1);
            int target = source + 1 + random.nextInt(NODES - 1 - source);
            if (seen.add((long) source * NODES + target)) {
                edges.add(TestTopologies.edge("e" + edges.size(), "n" + source, "n" + target));
            }
        }
        return new Topology(nodes, edges);
    }

    /** Same design, different declaration order: the input the sort must ignore. */
    private static Topology shuffled(Topology topology, Random random) {
        List<CanvasNode> nodes = new ArrayList<>(topology.getNodes());
        List<CanvasEdge> edges = new ArrayList<>(topology.getEdges());
        Collections.shuffle(nodes, random);
        Collections.shuffle(edges, random);
        return new Topology(nodes, edges);
    }

    // ------------------------------------------------------------- the measurement

    private String orderOf(Shape shape) {
        return orderOf(topologyFor(shape));
    }

    private String orderOf(Topology topology) {
        return String.join(",", sorter.sort(graphBuilder.build(topology)));
    }

    /**
     * Runs the probe in a child JVM and returns its order.
     *
     * <p>The classpath is surefire's full test classpath when the run is under Maven
     * ({@code surefire.test.class.path}); {@code java.class.path} is the fallback for a
     * plain JUnit launch. Both are passed as one argument to {@code -cp}, so the
     * platform separator inside it is never re-parsed.
     */
    private static String orderInFreshJvm(Shape shape) throws IOException, InterruptedException {
        String executable = Path.of(System.getProperty("java.home"), "bin",
                isWindows() ? "java.exe" : "java").toString();
        String classpath = System.getProperty("surefire.test.class.path",
                System.getProperty("java.class.path"));

        Process process = new ProcessBuilder(
                executable, "-cp", classpath,
                OrderProbe.class.getName(), shape.name())
                .redirectErrorStream(true)
                .start();

        if (!process.waitFor(60, TimeUnit.SECONDS)) {
            process.destroyForcibly();
            fail("child JVM for " + shape + " did not finish in 60 s");
        }
        int exit = process.exitValue();
        String output;
        try (var stream = process.getInputStream()) {
            output = new String(stream.readAllBytes(), StandardCharsets.UTF_8);
        }
        assertEquals(0, exit, () -> "child JVM for " + shape + " failed:\n" + output);
        return output.trim();
    }

    private static boolean isWindows() {
        return System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
    }

    private long[] times(InternalGraph graph) {
        for (int i = 0; i < WARMUP_RUNS; i++) {
            sorter.sort(graph);
        }
        long[] nanos = new long[MEASURED_RUNS];
        for (int i = 0; i < MEASURED_RUNS; i++) {
            long start = System.nanoTime();
            sorter.sort(graph);
            nanos[i] = System.nanoTime() - start;
        }
        return nanos;
    }

    /** Nearest-rank percentile, matching the {@code Distribution} the platform reports. */
    private static double percentileMs(long[] nanos, double percentile) {
        long[] sorted = nanos.clone();
        Arrays.sort(sorted);
        int rank = (int) Math.ceil(percentile * sorted.length);
        return sorted[Math.max(0, rank - 1)] / 1_000_000.0;
    }

    /**
     * The order must be a permutation of the nodes that respects every edge.
     *
     * <p>Determinism alone would also hold for a consistently wrong order, so the
     * property is checked next to it: every node exactly once and every edge forward.
     */
    private static void assertValidOrder(InternalGraph graph, List<String> order) {
        assertEquals(graph.nodeCount(), order.size(), "every node must appear once");
        assertEquals(new HashSet<>(graph.getNodeMap().keySet()), new HashSet<>(order),
                "the order must be a permutation of the node ids");

        Map<String, Integer> position = new HashMap<>();
        for (int i = 0; i < order.size(); i++) {
            position.put(order.get(i), i);
        }
        graph.getAdjacencyList().forEach((source, neighbours) -> {
            for (String neighbour : neighbours) {
                assertTrue(position.get(source) < position.get(neighbour),
                        () -> source + " must precede its dependent " + neighbour);
            }
        });
    }

    // -------------------------------------------------------------------- the table

    private static boolean headerPrinted;

    private static void printDeterminismRow(Shape shape) {
        if (!headerPrinted) {
            System.out.printf(Locale.ROOT,
                    "%n topological scheduling, %d shuffled reconstructions + %d fresh JVMs per shape%n",
                    RECONSTRUCTIONS, CHILD_JVM_RUNS);
            System.out.printf(Locale.ROOT,
                    " %-11s %15s %6s %12s%n",
                    "shape", "reconstructions", "jvms", "mismatches");
            headerPrinted = true;
        }
        System.out.printf(Locale.ROOT,
                " %-11s %15d %6d %12d%n",
                shape, RECONSTRUCTIONS, CHILD_JVM_RUNS, 0);
    }

    private static boolean costHeaderPrinted;

    private static void printCostRow(Shape shape, InternalGraph graph, long[] nanos) {
        if (!costHeaderPrinted) {
            System.out.printf(Locale.ROOT,
                    "%n topological sort, %d timed runs after %d warmup (milliseconds)%n",
                    MEASURED_RUNS, WARMUP_RUNS);
            System.out.printf(Locale.ROOT,
                    " %-11s %5s %5s %9s %9s %9s %9s%n",
                    "shape", "nodes", "edges", "p50", "p95", "p99", "max");
            costHeaderPrinted = true;
        }
        System.out.printf(Locale.ROOT,
                " %-11s %5d %5d %9.4f %9.4f %9.4f %9.4f%n",
                shape, graph.nodeCount(), graph.edgeCount(),
                percentileMs(nanos, 0.50), percentileMs(nanos, 0.95),
                percentileMs(nanos, 0.99), Arrays.stream(nanos).max().orElse(0) / 1_000_000.0);
    }

    /**
     * The child-JVM entry point: prints one shape's order for the parent to diff.
     *
     * <p>It lives next to the shapes so parent and child build the graph with the same
     * code; a copy in the child would let the two drift apart and the diff would pass
     * vacuously.
     */
    public static final class OrderProbe {

        private OrderProbe() {
        }

        public static void main(String[] args) {
            Topology topology = topologyFor(Shape.valueOf(args[0]));
            InternalGraph graph = new GraphBuilder().build(topology);
            System.out.println(String.join(",", new TopologicalSorter().sort(graph)));
        }
    }
}
