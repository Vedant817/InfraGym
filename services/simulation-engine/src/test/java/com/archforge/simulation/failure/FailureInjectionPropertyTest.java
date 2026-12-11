package com.archforge.simulation.failure;

import com.archforge.contracts.canvas.NodeType;
import com.archforge.contracts.graph.CompiledEdge;
import com.archforge.contracts.graph.CompiledGraph;
import com.archforge.contracts.graph.CompiledNode;
import com.archforge.contracts.lifecycle.ScenarioType;
import com.archforge.simulation.support.TestGraphs;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Failure injection as an invariant over generated topologies, not as examples.
 *
 * <h2>Why a property test</h2>
 * {@link FailureInjectorTest} pins the cases someone thought of: a compute outage on
 * a chain, a cache outage on a read-through graph, one seed twice. But the failure
 * plan is the only part of the simulator that decides <em>which</em> components go
 * down, so its mistakes are not arithmetic slips -- they are whole-run verdicts. A
 * plan that fails the load balancer reports a clean run for an architecture that
 * never received a request; a plan that fails a cache for a "database saturation"
 * scenario scores the wrong component. Those mistakes hide in the combination of
 * graph shape and target category, which examples sample thinly.
 *
 * <p>So this test generates {@value #GRAPH_COUNT} topologies -- one to twenty nodes,
 * each type drawn from all of {@link NodeType}, random acyclic edges -- and for every
 * {@link ScenarioType} and every seed checks the plan against independently derived
 * properties:
 * <ol>
 *   <li><b>Blast radius.</b> Every failed node belongs to the scenario's declared
 *       category (a cache is storage to the type system but not to a database
 *       scenario), each failure's {@code affectedNodeIds} equals the reachability
 *       closure computed here from the edge list, and {@code blastRadius} equals its
 *       direct dependents. The injector's own BFS is not used to check its own
 *       output.</li>
 *   <li><b>Count.</b> Exactly {@code min(N, max(1, ceil(fraction * N)))} of the N
 *       resolved targets fail -- the rule in {@code FailureInjector.plan}, asserted
 *       as a formula rather than compared with the injector's variable.</li>
 *   <li><b>Determinism.</b> The same seed yields the identical failed-node sequence
 *       (the plan is ordered, so this is stronger than set equality); another seed
 *       is allowed to differ but must not throw.</li>
 *   <li><b>Degenerate inputs.</b> A scenario with {@code FailureTarget.NONE} fails
 *       nothing, and an empty graph fails nothing for every scenario.</li>
 * </ol>
 *
 * <h2>What the code actually does when no node matches</h2>
 * The research matrix originally asked for "no failure when none match (with a
 * warning)". The injector deliberately does the opposite: it widens to the
 * non-entry-point interior components, and only falls back to an entry point when
 * there is nothing else (see {@link FailureInjector}). That is the behaviour its
 * Javadoc argues for and {@link FailureInjectorTest#widensWhenNothingMatches} already
 * pins, so the property asserted here is the real contract -- never a throw, and a
 * failure whenever the graph has any non-observability node -- rather than a guessed
 * empty plan. The matrix entry is updated to match.
 *
 * <p>Each generated graph is described in a failure message by its node types and
 * edge list, and the generator is seeded, so a violation is reproducible from the
 * message alone.
 */
class FailureInjectionPropertyTest {

    /** Research-matrix plan: at least a thousand graphs. */
    private static final int GRAPH_COUNT = 1000;

    /** Fixed so a failure message names the same graph on every run. */
    private static final long TOPOLOGY_SEED = 20261211L;

    /** Two seeds per scenario: enough to check reproducibility and seed sensitivity. */
    private static final long[] SEEDS = {1L, 42L};

    /** Upper bound from the matrix plan: twenty nodes keeps every type in play. */
    private static final int MAX_NODES = 20;

    /**
     * The engine's configured node ceiling: {@code max-nodes: ${MAX_NODES:500}} in
     * {@code application.yml}. The shuffle regression is sized to it because that is
     * the largest target list a real run can hand the injector.
     */
    private static final int CONFIGURED_MAX_NODES = 500;

    /** Ceiling-sized graphs: several shapes, so the shuffle is not guarded by one ordering. */
    private static final int CEILING_GRAPH_COUNT = 3;

    /**
     * Seeds per ceiling graph.
     *
     * <p>Measured: the broken comparator threw in only a few percent of sorts even at
     * 500 targets, so a handful of seeds is not a guard -- 100 seeds x 2 plans x 3
     * graphs is hundreds of sorts, where not throwing once would be the coincidence.
     */
    private static final int CEILING_SEEDS = 100;

    /** Chance of a link between consecutive nodes; local edges keep the downstream walk small. */
    private static final int CEILING_LINK_PERCENT = 30;

    /** Edge probability, high enough that most graphs are connected-ish. */
    private static final int EDGE_PERCENT = 30;

    /** Long enough that the injector's start/duration window is not clamped to one tick. */
    private static final long TICKS = 60;

    private final FailureInjector injector = new FailureInjector();

    /**
     * Aggregate counters for the results table, per scenario:
     * {@code {runs, matchingNodes, failedNodes, widenedRuns, violations}}.
     *
     * <p>Kept in the test rather than a separate harness so the table in
     * {@code docs/BENCHMARKS.md} is printed by the same code that asserts it.
     */
    private final Map<ScenarioType, long[]> table = new LinkedHashMap<>();

    /** Which of 0 / 1 / N matching nodes each scenario actually saw. */
    private final Map<ScenarioType, boolean[]> coverage = new LinkedHashMap<>();

    /** Every node type the generator drew, asserted to be all of them at the end. */
    private final EnumSet<NodeType> generatedTypes = EnumSet.noneOf(NodeType.class);

    @Test
    @DisplayName("failure plans hold their category, count, determinism and blast-radius properties over 1000 generated topologies")
    void failurePlansHoldTheirProperties() {
        Random topologies = new Random(TOPOLOGY_SEED);
        List<String> violations = new ArrayList<>();

        for (int index = 0; index < GRAPH_COUNT; index++) {
            CompiledGraph graph = randomGraph(topologies, index);
            for (ScenarioType scenario : ScenarioType.values()) {
                for (long seed : SEEDS) {
                    int before = violations.size();
                    Run run = check(graph, scenario, seed, violations);
                    record(scenario, run, violations.size() - before);
                }
            }
        }

        printTable(violations.size());

        assertThat(generatedTypes)
                .as("the corpus drew every node type")
                .containsExactlyInAnyOrder(NodeType.values());
        for (ScenarioType scenario : ScenarioType.values()) {
            if (scenario.injectsFailures()) {
                assertThat(coverage.get(scenario))
                        .as("0/1/N matching-node coverage for %s", scenario)
                        .containsExactly(true, true, true);
            }
        }
        assertThat(violations).as("property violations").isEmpty();
    }

    @Test
    @DisplayName("an empty graph fails nothing for every scenario and seed")
    void emptyGraphFailsNothing() {
        CompiledGraph empty = TestGraphs.graph("Empty", List.of(), List.of());
        for (ScenarioType scenario : ScenarioType.values()) {
            for (long seed : SEEDS) {
                assertThat(injector.plan(empty, scenario, seed, TICKS))
                        .as("%s on an empty graph", scenario)
                        .isEmpty();
            }
        }
    }

    @Test
    @DisplayName("a graph with no matching node widens instead of failing nothing, and only does nothing when there is nothing to widen to")
    void noMatchingNodeWidens() {
        // The matrix's original wording ("no failure when none match") is not what the
        // code does, deliberately: a DATABASE_OVERLOAD run that broke nothing would be
        // labelled as a database test and measure nothing. The real contract is widening.
        CompiledGraph computeOnly = TestGraphs.graph("Compute only",
                List.of(TestGraphs.service("api")), List.of());

        List<FailureInjector.Failure> plan =
                injector.plan(computeOnly, ScenarioType.DATABASE_OVERLOAD, 3L, TICKS);

        assertThat(plan).isNotEmpty();
        assertThat(plan.get(0).nodeType()).isEqualTo(NodeType.SERVICE.getValue());

        // The one case where nothing can fail: every node is observability, so there is
        // no failure a caller could observe. Empty, not a throw.
        CompiledGraph monitoringOnly = TestGraphs.graph("Monitoring only",
                List.of(TestGraphs.monitoring("grafana")), List.of());
        assertThat(injector.plan(monitoringOnly, ScenarioType.DATABASE_OVERLOAD, 3L, TICKS)).isEmpty();
    }

    /**
     * The shuffle regression: at the configured 500-node ceiling, planning must not
     * throw, and must stay both reproducible and seed-driven.
     *
     * <p>Selection used to sort targets with a comparator that called
     * {@code random.nextInt()} on every comparison. A comparator must be consistent
     * with itself, but TimSort is free to compare the same pair repeatedly, and when
     * the answers disagree it throws {@code IllegalArgumentException: Comparison
     * method violates its general contract!} -- measured at 1 in 100 sorts of 40
     * targets (see {@code docs/BENCHMARKS.md} §11), and still only a few percent at
     * 500, which is why the guard is hundreds of sorts rather than one lucky case.
     * The exception escapes {@code plan} and aborts the whole run.
     *
     * <p>Every node is a compute target, so the shuffled list is all 500 nodes -- the
     * largest a real run can produce -- and the plans stay cheap because the edges
     * are local.
     *
     * <p>Same-seed equality alone would also pass for a "shuffle" that returned the
     * input order, so the test additionally requires the orders to differ across
     * seeds: randomising which components fail is the feature, determinism is only
     * the constraint on it.
     */
    @Test
    @DisplayName("500-node plans never throw, and are reproducible per seed but vary across seeds")
    void ceilingSizedPlansNeverThrow() {
        Random topologies = new Random(TOPOLOGY_SEED);
        Set<List<String>> orders = new LinkedHashSet<>();
        for (int index = 0; index < CEILING_GRAPH_COUNT; index++) {
            CompiledGraph graph = ceilingGraph(topologies, index);
            for (long seed = 0; seed < CEILING_SEEDS; seed++) {
                List<String> first = ids(injector.plan(graph, ScenarioType.SERVICE_FAILURE, seed, TICKS));
                List<String> again = ids(injector.plan(graph, ScenarioType.SERVICE_FAILURE, seed, TICKS));
                assertThat(again)
                        .as("%s, seed %d: the same seed must reproduce the ordered plan",
                                graph.getName(), seed)
                        .isEqualTo(first);
                orders.add(first);
            }
        }
        assertThat(orders)
                .as("different seeds must be able to select different orders")
                .hasSizeGreaterThan(1);
    }

    // ------------------------------------------------------------------ the property

    /**
     * Checks one (graph, scenario, seed) plan.
     *
     * @return what the plan resolved to, for the results table
     */
    private Run check(CompiledGraph graph, ScenarioType scenario, long seed, List<String> violations) {
        ScenarioType.FailureTarget target = scenario.getFailureTarget();
        List<CompiledNode> candidates = graph.getNodes().stream()
                .filter(node -> !node.getType().isObservability())
                .toList();
        int matching = (int) candidates.stream().filter(node -> isTargeted(node.getType(), target)).count();

        List<FailureInjector.Failure> first;
        try {
            first = injector.plan(graph, scenario, seed, TICKS);
        } catch (RuntimeException ex) {
            violation(violations, graph, scenario, seed, "threw " + ex);
            return new Run(matching, 0, false);
        }

        // Same seed, same ordered plan. Stronger than the set equality the plan asks
        // for, and it is what "a P99 can be compared with a P99" actually needs.
        try {
            List<String> again = injector.plan(graph, scenario, seed, TICKS).stream()
                    .map(FailureInjector.Failure::nodeId).toList();
            List<String> firstIds = first.stream().map(FailureInjector.Failure::nodeId).toList();
            if (!firstIds.equals(again)) {
                violation(violations, graph, scenario, seed,
                        "same seed produced " + firstIds + " then " + again);
            }
        } catch (RuntimeException ex) {
            violation(violations, graph, scenario, seed, "a repeated same-seed plan threw " + ex);
        }

        // A different seed is allowed to select differently; it is not allowed to fail.
        try {
            injector.plan(graph, scenario, seed + 1, TICKS);
        } catch (RuntimeException ex) {
            violation(violations, graph, scenario, seed, "a different seed threw " + ex);
        }

        if (target == ScenarioType.FailureTarget.NONE) {
            if (!first.isEmpty()) {
                violation(violations, graph, scenario, seed, "a NONE target planned " + ids(first));
            }
            return new Run(matching, first.size(), false);
        }

        for (FailureInjector.Failure failure : first) {
            NodeType type = NodeType.findByValue(failure.nodeType());
            if (type == null || type.isObservability()) {
                violation(violations, graph, scenario, seed,
                        "planned a failure on " + failure.nodeId() + " with type " + failure.nodeType());
                continue;
            }
            Set<String> reachable = reachableFrom(graph.getEdges(), failure.nodeId());
            if (!failure.affectedNodeIds().equals(reachable)) {
                violation(violations, graph, scenario, seed,
                        "affected of " + failure.nodeId() + " is " + failure.affectedNodeIds()
                                + " but the reachability closure is " + reachable);
            }
            int direct = directDependents(graph.getEdges(), failure.nodeId());
            if (failure.blastRadius() != direct) {
                violation(violations, graph, scenario, seed,
                        "blast radius of " + failure.nodeId() + " is " + failure.blastRadius()
                                + " but it has " + direct + " direct dependent(s)");
            }
        }

        if (matching > 0) {
            int expected = expectedCount(matching, scenario.getFailureFraction());
            if (first.size() != expected) {
                violation(violations, graph, scenario, seed,
                        "failed " + first.size() + " of " + matching + " matching node(s), expected " + expected);
            }
            for (FailureInjector.Failure failure : first) {
                NodeType type = NodeType.findByValue(failure.nodeType());
                if (type == null || !isTargeted(type, target)) {
                    violation(violations, graph, scenario, seed,
                            "failed " + failure.nodeId() + " (" + failure.nodeType()
                                    + ") outside the " + target + " target");
                }
            }
        } else if (target == ScenarioType.FailureTarget.ALL) {
            // ALL matches every candidate, so zero matching means the graph has no
            // non-observability node at all.
            if (!first.isEmpty()) {
                violation(violations, graph, scenario, seed, "an ALL target with no candidate planned " + ids(first));
            }
        } else {
            // No node of the requested category: the injector widens (see the class
            // Javadoc). Interior components first, entry points only as the last resort.
            List<CompiledNode> resolved = candidates.stream()
                    .filter(node -> !node.getType().canBeEntryPoint())
                    .toList();
            if (resolved.isEmpty()) {
                resolved = candidates;
            }
            if (resolved.isEmpty()) {
                if (!first.isEmpty()) {
                    violation(violations, graph, scenario, seed,
                            "no candidate to widen to but planned " + ids(first));
                }
            } else {
                int expected = expectedCount(resolved.size(), scenario.getFailureFraction());
                if (first.size() != expected) {
                    violation(violations, graph, scenario, seed,
                            "widened to " + resolved.size() + " node(s) but failed "
                                    + first.size() + ", expected " + expected);
                }
                Set<String> resolvedIds = resolved.stream()
                        .map(CompiledNode::getId)
                        .collect(Collectors.toCollection(LinkedHashSet::new));
                for (FailureInjector.Failure failure : first) {
                    if (!resolvedIds.contains(failure.nodeId())) {
                        violation(violations, graph, scenario, seed,
                                "widened outside " + resolvedIds + " to " + failure.nodeId());
                    }
                }
            }
            return new Run(matching, first.size(), !candidates.isEmpty());
        }
        return new Run(matching, first.size(), false);
    }

    /**
     * The count rule from {@code FailureInjector.plan}: round the fraction of the
     * resolved targets up, never below one for a non-empty set, never above the set.
     */
    private int expectedCount(int targets, double fraction) {
        return Math.min(targets, Math.max(1, (int) Math.ceil(targets * fraction)));
    }

    /**
     * The scenario's declared category, restated independently of the injector.
     *
     * <p>Deliberately a second copy: a test that calls the production predicate proves
     * only that the code equals itself. The cache exclusion is the one non-obvious
     * rule -- a cache is storage by {@link NodeType}, but "database saturation" must
     * not take it down.
     */
    private boolean isTargeted(NodeType type, ScenarioType.FailureTarget target) {
        return switch (target) {
            case NONE -> false;
            case ALL -> true;
            case COMPUTE -> type.isCompute();
            case STORAGE -> type.isStorage() && type != NodeType.CACHE;
            case CACHE -> type == NodeType.CACHE;
            case MESSAGING -> type.isMessaging();
            case NETWORK -> type.isNetwork();
        };
    }

    /** Reachability closure from the edge list (self included), not from the node's adjacency. */
    private Set<String> reachableFrom(List<CompiledEdge> edges, String start) {
        Map<String, List<String>> downstream = new LinkedHashMap<>();
        for (CompiledEdge edge : edges) {
            downstream.computeIfAbsent(edge.getSource(), key -> new ArrayList<>()).add(edge.getTarget());
        }
        Set<String> reachable = new LinkedHashSet<>();
        reachable.add(start);
        Deque<String> frontier = new ArrayDeque<>(List.of(start));
        while (!frontier.isEmpty()) {
            String current = frontier.poll();
            for (String next : downstream.getOrDefault(current, List.of())) {
                if (reachable.add(next)) {
                    frontier.add(next);
                }
            }
        }
        return reachable;
    }

    /** Distinct direct dependents, i.e. out-degree over the edge list. */
    private int directDependents(List<CompiledEdge> edges, String nodeId) {
        return (int) edges.stream()
                .filter(edge -> edge.getSource().equals(nodeId))
                .map(CompiledEdge::getTarget)
                .distinct()
                .count();
    }

    // ------------------------------------------------------------------ generation

    /**
     * A topology at the engine's configured ceiling whose every node is a compute
     * target.
     *
     * <p>All-service so the shuffle always receives {@link #CONFIGURED_MAX_NODES}
     * elements: the broken comparator fails only probabilistically, so the guard
     * wants the longest list every time rather than whatever count a mixed graph
     * happens to draw for one category.
     *
     * <p>Local forward edges only, and ranks declared as the index (a legal order,
     * since every edge points forward). A dense random graph would make each plan
     * wander the whole graph for every failure and dominate the test with the
     * injector's per-node lookups; this test is about the shuffle, and the 1000-graph
     * corpus above covers shape. Declared ascending ranks also keep the per-target
     * topological sort linear instead of it becoming the cost.
     */
    private CompiledGraph ceilingGraph(Random random, int index) {
        int nodeCount = CONFIGURED_MAX_NODES;
        List<CompiledNode> nodes = new ArrayList<>(nodeCount);
        for (int i = 0; i < nodeCount; i++) {
            nodes.add(TestGraphs.builder("n" + i, NodeType.SERVICE, i).build());
        }

        List<CompiledEdge> edges = new ArrayList<>();
        for (int i = 0; i + 1 < nodeCount; i++) {
            if (random.nextInt(100) < CEILING_LINK_PERCENT) {
                edges.add(TestGraphs.edge("n" + i, "n" + (i + 1)));
            }
        }
        return TestGraphs.graphWithDeclaredRanks("ceiling-" + index + "-" + nodeCount + "n", nodes, edges);
    }

    /**
     * One random topology of the corpus size: one to {@link #MAX_NODES} nodes at
     * {@link #EDGE_PERCENT} density.
     */
    private CompiledGraph randomGraph(Random random, int index) {
        int nodeCount = 1 + random.nextInt(MAX_NODES);
        return randomGraph(random, "random-" + index + "-" + nodeCount + "n", nodeCount, EDGE_PERCENT);
    }

    /**
     * One random topology of an explicit size and density.
     *
     * <p>Edges only point from a lower index to a higher one, so the graph is acyclic
     * by construction and the rank the fixture derives is the one a compiler would
     * publish. Duplicate edges are impossible for the same reason (each ordered pair is
     * visited once), which keeps out-degree -- the blast radius -- unambiguous.
     */
    private CompiledGraph randomGraph(Random random, String name, int nodeCount, int edgePercent) {
        NodeType[] types = NodeType.values();
        List<CompiledNode> nodes = new ArrayList<>(nodeCount);
        for (int i = 0; i < nodeCount; i++) {
            NodeType type = types[random.nextInt(types.length)];
            generatedTypes.add(type);
            nodes.add(TestGraphs.bare("n" + i, type));
        }

        List<CompiledEdge> edges = new ArrayList<>();
        for (int from = 0; from < nodeCount; from++) {
            for (int to = from + 1; to < nodeCount; to++) {
                if (random.nextInt(100) < edgePercent) {
                    edges.add(TestGraphs.edge("n" + from, "n" + to));
                }
            }
        }
        return TestGraphs.graph(name, nodes, edges);
    }

    // ------------------------------------------------------------------ reporting

    private void record(ScenarioType scenario, Run run, int violations) {
        long[] row = table.computeIfAbsent(scenario, key -> new long[5]);
        row[0]++;
        row[1] += run.matching();
        row[2] += run.failed();
        if (run.widened()) {
            row[3]++;
        }
        row[4] += violations;

        boolean[] buckets = coverage.computeIfAbsent(scenario, key -> new boolean[3]);
        buckets[run.matching() == 0 ? 0 : run.matching() == 1 ? 1 : 2] = true;
    }

    private void printTable(int totalViolations) {
        System.out.println("scenario,runs,matchingNodes,failedNodes,widenedRuns,violations");
        table.forEach((scenario, row) -> System.out.printf("%s,%d,%d,%d,%d,%d%n",
                scenario.getValue(), row[0], row[1], row[2], row[3], row[4]));
        System.out.println("total," + GRAPH_COUNT * ScenarioType.values().length * SEEDS.length
                + ",,,," + totalViolations);
    }

    private void violation(List<String> violations, CompiledGraph graph, ScenarioType scenario,
                           long seed, String message) {
        violations.add("[" + scenario + " seed=" + seed + "] " + graph.getName() + " " + describe(graph)
                + ": " + message);
    }

    private String describe(CompiledGraph graph) {
        String nodes = graph.getNodes().stream()
                .map(node -> node.getId() + ":" + node.getType().getValue())
                .collect(Collectors.joining(",", "nodes=[", "]"));
        String edges = graph.getEdges().stream()
                .map(edge -> edge.getSource() + "->" + edge.getTarget())
                .collect(Collectors.joining(",", " edges=[", "]"));
        return nodes + edges;
    }

    private List<String> ids(List<FailureInjector.Failure> plan) {
        return plan.stream().map(FailureInjector.Failure::nodeId).toList();
    }

    /** What one plan resolved to, for the table. */
    private record Run(int matching, int failed, boolean widened) {
    }
}
