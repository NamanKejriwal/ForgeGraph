package com.forgegraph.graph;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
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
 *
 * <p>The search keeps its own stack instead of recursing, so the depth of a dependency chain is limited by memory
 * and not by the thread's call stack: a cycle at the end of a very long chain is reported like any other.
 */
public final class CycleDetector {

    private enum Color { WHITE, GRAY, BLACK }

    /** One node being explored: its dependencies, and how many of them have been looked at so far. */
    private static final class Frame {
        private final String node;
        private final List<String> dependencies;
        private int next;

        Frame(String node, List<String> dependencies) {
            this.node = node;
            this.dependencies = dependencies;
        }
    }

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
                Optional<List<String>> cycle = search(root, graph, color);
                if (cycle.isPresent()) {
                    return cycle;
                }
            }
        }
        return Optional.empty();
    }

    private static Optional<List<String>> search(String root, DependencyGraph graph, Map<String, Color> color) {
        Deque<Frame> stack = new ArrayDeque<>();
        List<String> path = new ArrayList<>(); // exactly the GRAY nodes, in visiting order
        enter(root, graph, color, stack, path);

        while (!stack.isEmpty()) {
            Frame frame = stack.peek();
            if (frame.next == frame.dependencies.size()) {
                color.put(frame.node, Color.BLACK); // every dependency explored, no cycle through this node
                path.remove(path.size() - 1);
                stack.pop();
                continue;
            }
            String dependency = frame.dependencies.get(frame.next++);
            Color state = color.get(dependency);
            if (state == Color.GRAY) {
                // Back edge: the cycle is the part of the path from 'dependency' onwards, closed again.
                List<String> cycle = new ArrayList<>(path.subList(path.indexOf(dependency), path.size()));
                cycle.add(dependency);
                return Optional.of(List.copyOf(cycle));
            }
            if (state == Color.WHITE) {
                enter(dependency, graph, color, stack, path);
            }
        }
        return Optional.empty();
    }

    private static void enter(
            String node, DependencyGraph graph, Map<String, Color> color, Deque<Frame> stack, List<String> path) {
        color.put(node, Color.GRAY);
        path.add(node);
        stack.push(new Frame(node, graph.dependenciesOf(node)));
    }
}
