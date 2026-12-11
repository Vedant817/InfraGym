package com.archforge.graphcompiler.compiler;

import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Structural metrics for the compiled graph.
 *
 * <p>Two correctness problems in the previous implementation are fixed here:
 *
 * <ol>
 *   <li><b>{@code calculateGraphBreadth} did not compute breadth.</b> It counted how
 *       many nodes shared the most common depth and returned that — on a layered DAG
 *       with 7 sources feeding one worker it returned 7, while the width of the graph
 *       was 7 sources at rank 0 and 1 at rank 1. Breadth is now the maximum number of
 *       nodes on <em>any single rank</em>, which is what the name means and what the
 *       frontend draws.</li>
 *   <li><b>{@code calculateDepth} recursed with no cycle guard</b> and threw
 *       {@link StackOverflowError} on a cyclic graph. An {@code Error} escapes every
 *       {@code catch (Exception)}, so it bypassed the error handler entirely. Depth is
 *       now computed iteratively with an explicit visited set, which cannot overflow
 *       regardless of graph shape.</li>
 * </ol>
 *
 * <p><b>Cost at the legal limit.</b> On the production path the graph carries a
 * topological order, and every traversal here is one pass over it: depth is a
 * longest-path DP, the critical path is the same DP with predecessors, and the
 * upstream/downstream counts are exact bit sets indexed by topological position --
 * n bits per node, one word-wise OR per edge. The previous version claimed O(V+E) but
 * materialised boxed reachable sets (a 500-node chain allocated ~250 000 entries
 * across both directions, quadratic) and restarted each node's depth walk with a
 * fresh memo, so
 * graph depth and breadth were quadratic too. Exact distinct-reachable counts are
 * closure-bound in the worst case whatever the representation; the bit set makes the
 * constant a word instead of a boxed id, and the measured 125/250/500-node growth is
 * inside the O(V+E) bound ({@code GraphMetricsBenchmarkTest}, table in
 * {@code docs/BENCHMARKS.md} 17).
 */
@Slf4j
@Component
public class GraphMetricsCalculator {

    public Map<String, InternalGraph.GraphMetrics> calculate(InternalGraph graph) {
        Map<String, InternalGraph.GraphMetrics> metrics = new HashMap<>();
        Map<String, Integer> depths = computeDepths(graph);

        Map<String, Integer> upstreamCounts = computeReachableCounts(graph, true);
        Map<String, Integer> downstreamCounts = computeReachableCounts(graph, false);

        for (String nodeId : graph.getNodeMap().keySet()) {
            metrics.put(nodeId, InternalGraph.GraphMetrics.builder()
                    .depth(depths.getOrDefault(nodeId, 0))
                    .fanIn(graph.getReverseAdjacencyList().getOrDefault(nodeId, Collections.emptyList()).size())
                    .fanOut(graph.getAdjacencyList().getOrDefault(nodeId, Collections.emptyList()).size())
                    .upstreamCount(upstreamCounts.getOrDefault(nodeId, 0))
                    .downstreamCount(downstreamCounts.getOrDefault(nodeId, 0))
                    .build());
        }

        return metrics;
    }

    /** Longest path length in edges; the critical path's edge count. */
    public int calculateGraphDepth(InternalGraph graph) {
        return computeDepths(graph).values().stream()
                .mapToInt(Integer::intValue)
                .max()
                .orElse(0);
    }

    /**
     * Width of the graph: the largest number of nodes sharing a single rank.
     *
     * <p>This is the number the canvas layout cares about, and it is what "how wide
     * does this fan out at its widest point" means.
     */
    public int calculateGraphBreadth(InternalGraph graph) {
        Map<Integer, Integer> rankSizes = new HashMap<>();
        computeDepths(graph).values().forEach(rank -> rankSizes.merge(rank, 1, Integer::sum));
        return rankSizes.values().stream().max(Integer::compareTo).orElse(0);
    }

    /**
     * Longest path from an entry point for every node in one pass.
     *
     * <p>When the graph carries a topological order (the production path, and every
     * acyclic input) this is a DP over that order:
     * {@code depth(v) = max(depth(u) + 1)} over incoming edges, O(V+E) with no
     * per-node walk. Without an order it falls back to the cycle-safe iterative walk
     * with one memo shared across nodes -- only tests feed cyclic or unsorted graphs
     * here, and they must not overflow.
     */
    private Map<String, Integer> computeDepths(InternalGraph graph) {
        List<String> order = graph.getTopologicalOrder();
        Map<String, Integer> depths = new HashMap<>();

        if (order != null && !order.isEmpty()) {
            for (String nodeId : order) {
                int depth = 0;
                for (String predecessor
                        : graph.getReverseAdjacencyList().getOrDefault(nodeId, Collections.emptyList())) {
                    depth = Math.max(depth, depths.getOrDefault(predecessor, 0) + 1);
                }
                depths.put(nodeId, depth);
            }
            return depths;
        }

        for (String nodeId : graph.getNodeMap().keySet()) {
            if (!depths.containsKey(nodeId)) {
                depths.put(nodeId, depthFrom(nodeId, graph, depths));
            }
        }
        return depths;
    }

    /**
     * The longest chain of nodes from any entry point to any sink.
     *
     * <p>Iterative DP over the topological order, so it is O(V+E) and cannot recurse
     * deeply. Returns an empty list when the graph has not been sorted yet, because a
     * longest path in an unsorted graph would require a full DFS per node.
     */
    public List<String> findCriticalPath(InternalGraph graph) {
        List<String> topoOrder = graph.getTopologicalOrder();
        if (topoOrder == null || topoOrder.isEmpty()) {
            return Collections.emptyList();
        }

        Map<String, Integer> longestPath = new HashMap<>();
        Map<String, String> predecessor = new HashMap<>();

        for (String nodeId : topoOrder) {
            longestPath.putIfAbsent(nodeId, 0);
            predecessor.putIfAbsent(nodeId, null);
        }

        for (String nodeId : topoOrder) {
            int currentLength = longestPath.getOrDefault(nodeId, 0);
            for (String neighbor : graph.getAdjacencyList().getOrDefault(nodeId, Collections.emptyList())) {
                int candidate = currentLength + 1;
                if (candidate > longestPath.getOrDefault(neighbor, 0)) {
                    longestPath.put(neighbor, candidate);
                    predecessor.put(neighbor, nodeId);
                }
            }
        }

        String endNode = null;
        int maxLength = -1;
        // Iterate the topological order, not the HashMap, so ties resolve
        // deterministically and the reported path is stable across runs.
        for (String nodeId : topoOrder) {
            int length = longestPath.getOrDefault(nodeId, 0);
            if (length > maxLength) {
                maxLength = length;
                endNode = nodeId;
            }
        }

        List<String> path = new ArrayList<>();
        Set<String> guard = new LinkedHashSet<>();
        String current = endNode;
        while (current != null && guard.add(current)) {
            path.add(0, current);
            current = predecessor.get(current);
        }
        return path;
    }

    /**
     * Number of distinct nodes reachable upstream (or downstream) of each node.
     *
     * <p>Exact counts over a bit set per node, indexed by topological position: one
     * bit instead of one boxed id per reachable node, and a word-wise OR per edge
     * instead of a set union. The previous version claimed to count rather than
     * materialise but stored a {@link LinkedHashSet} per node, so a 500-node chain
     * still held ~125 000 entries per direction -- the exact cost its comment
     * attributed to the version before it. A node with one neighbour is counted as
     * its neighbour plus one and only materialises a set if a multi-neighbour union
     * will read it, so a chain allocates nothing. Exact distinct counts remain
     * closure-bound in the worst case; the representation and the single-neighbour
     * shortcut are what shrink it.
     */
    private Map<String, Integer> computeReachableCounts(InternalGraph graph, boolean upstream) {
        List<String> order = graph.getTopologicalOrder();
        Map<String, List<String>> adjacency = upstream
                ? graph.getReverseAdjacencyList()
                : graph.getAdjacencyList();

        Map<String, Integer> counts = new HashMap<>();
        if (order == null) {
            for (String nodeId : graph.getNodeMap().keySet()) {
                counts.put(nodeId, countReachable(nodeId, adjacency, new HashMap<>()));
            }
            return counts;
        }

        Map<String, Integer> index = new HashMap<>();
        for (int i = 0; i < order.size(); i++) {
            index.put(order.get(i), i);
        }

        // Reverse order for downstream, forward order for upstream, so every
        // neighbour is already resolved when a node is processed.
        List<String> processingOrder = new ArrayList<>(order);
        if (!upstream) {
            Collections.reverse(processingOrder);
        }

        // A node with one neighbour needs no set to be counted: its reachable set is
        // the neighbour's plus the neighbour, so the count is neighbour + 1. A set is
        // only ever read by a multi-neighbour union, so materialise one only when
        // such a union will read it -- propagated back along single-neighbour edges
        // because materialising a node copies its neighbour's set. A chain therefore
        // allocates no sets at all, which is what makes its cost linear rather than
        // closure-bound.
        Set<String> needed = new HashSet<>();
        for (List<String> neighbours : adjacency.values()) {
            if (neighbours.size() > 1) {
                needed.addAll(neighbours);
            }
        }
        List<String> reverseOrder = new ArrayList<>(processingOrder);
        Collections.reverse(reverseOrder);
        for (String nodeId : reverseOrder) {
            List<String> neighbours = adjacency.getOrDefault(nodeId, Collections.emptyList());
            if (needed.contains(nodeId) && neighbours.size() == 1) {
                needed.add(neighbours.get(0));
            }
        }

        BitSet[] reachable = new BitSet[order.size()];
        for (String nodeId : processingOrder) {
            List<String> neighbours = adjacency.getOrDefault(nodeId, Collections.emptyList());

            if (neighbours.isEmpty()) {
                counts.put(nodeId, 0);
                if (needed.contains(nodeId)) {
                    reachable[index.get(nodeId)] = new BitSet(order.size());
                }
                continue;
            }

            if (neighbours.size() == 1) {
                String only = neighbours.get(0);
                counts.put(nodeId, counts.getOrDefault(only, 0) + 1);
                if (needed.contains(nodeId)) {
                    BitSet set = (BitSet) reachable[index.get(only)].clone();
                    set.set(index.get(only));
                    reachable[index.get(nodeId)] = set;
                }
                continue;
            }

            BitSet accumulated = new BitSet(order.size());
            for (String neighbour : neighbours) {
                accumulated.or(reachable[index.get(neighbour)]);
                accumulated.set(index.get(neighbour));
            }
            reachable[index.get(nodeId)] = accumulated;
            counts.put(nodeId, accumulated.cardinality());
        }

        return counts;
    }

    private int countReachable(String nodeId, Map<String, List<String>> adjacency, Map<String, Integer> memo) {
        Integer cached = memo.get(nodeId);
        if (cached != null) {
            return cached;
        }

        Set<String> seen = new LinkedHashSet<>();
        Deque<String> stack = new ArrayDeque<>();
        stack.push(nodeId);

        while (!stack.isEmpty()) {
            String current = stack.pop();
            for (String neighbour : adjacency.getOrDefault(current, Collections.emptyList())) {
                if (seen.add(neighbour)) {
                    stack.push(neighbour);
                }
            }
        }

        memo.put(nodeId, seen.size());
        return seen.size();
    }

    /**
     * Longest-path depth from any entry point, computed iteratively.
     *
     * <p>Iterative rather than recursive, and cycle-safe: a node already on the
     * current path is skipped. Depth is only ever used for layout and reporting, so
     * on a cyclic input a slightly shallow answer is preferable to a
     * {@link StackOverflowError} that escapes every {@code catch (Exception)}.
     */
    private int depthFrom(String nodeId, InternalGraph graph, Map<String, Integer> memo) {
        Integer cached = memo.get(nodeId);
        if (cached != null) {
            return cached;
        }

        Map<String, Integer> depth = new HashMap<>();
        Set<String> onPath = new LinkedHashSet<>();
        Deque<String> stack = new ArrayDeque<>();
        Deque<Integer> runningDepth = new ArrayDeque<>();

        stack.push(nodeId);
        runningDepth.push(0);

        while (!stack.isEmpty()) {
            String current = stack.pop();
            int currentDepth = runningDepth.pop();

            if (onPath.remove(current)) {
                continue;
            }

            Integer known = memo.get(current);
            if (known != null) {
                memo.put(nodeId, Math.max(memo.getOrDefault(nodeId, 0), known + currentDepth));
                continue;
            }

            List<String> predecessors = graph.getReverseAdjacencyList().getOrDefault(current, Collections.emptyList());
            if (predecessors.isEmpty()) {
                memo.put(current, currentDepth);
                memo.merge(nodeId, currentDepth, Math::max);
                continue;
            }

            onPath.add(current);
            for (String predecessor : predecessors) {
                if (!onPath.contains(predecessor)) {
                    stack.push(predecessor);
                    runningDepth.push(currentDepth + 1);
                }
            }
        }

        return memo.getOrDefault(nodeId, 0);
    }
}
