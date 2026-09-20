package com.forgegraph.graph;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Cycle detection by depth-first search with three colours.
 *
 * <ul>
 *   <li>WHITE: not visited yet</li>
 *   <li>GRAY: on the current DFS path (still being explored)</li>
 *   <li>BLACK: fully explored, no cycle reachable through it</li>
 * </ul>
 *
 * Reaching a GRAY node means the DFS has walked back into its own path, which is a cycle. Roots and
 * neighbours are visited in sorted order, so the same graph always reports the same cycle.
 */
public final class CycleDetector {

    private enum Color { WHITE, GRAY, BLACK }

    private CycleDetector() {
    }

    /**
     * Finds a cycle following dependency edges.
     *
     * @return the cycle with its first node repeated at the end, e.g. {@code [a, b, c, a]} for
     *         "a depends on b depends on c depends on a" (a self-loop is {@code [a, a]});
     *         empty if the graph is acyclic
     */
    public static Optional<List<String>> findCycle(DependencyGraph graph) {
        Map<String, Color> color = new HashMap<>();
        for (String target : graph.targets()) {
            color.put(target, Color.WHITE);
        }
        for (String root : graph.targets()) {
            if (color.get(root) == Color.WHITE) {
                Optional<List<String>> cycle = visit(root, graph, color, new ArrayList<>());
                if (cycle.isPresent()) {
                    return cycle;
                }
            }
        }
        return Optional.empty();
    }

    /** @param path the current DFS path, i.e. exactly the GRAY nodes in visiting order */
    private static Optional<List<String>> visit(
            String node, DependencyGraph graph, Map<String, Color> color, List<String> path) {
        color.put(node, Color.GRAY);
        path.add(node);

        for (String dependency : graph.dependenciesOf(node)) {
            Color state = color.get(dependency);
            if (state == Color.GRAY) {
                // Back edge: the cycle is the part of the path from 'dependency' onwards, closed again.
                List<String> cycle = new ArrayList<>(path.subList(path.indexOf(dependency), path.size()));
                cycle.add(dependency);
                return Optional.of(List.copyOf(cycle));
            }
            if (state == Color.WHITE) {
                Optional<List<String>> cycle = visit(dependency, graph, color, path);
                if (cycle.isPresent()) {
                    return cycle;
                }
            }
        }

        path.remove(path.size() - 1);
        color.put(node, Color.BLACK);
        return Optional.empty();
    }
}
