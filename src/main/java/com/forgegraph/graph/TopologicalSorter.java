package com.forgegraph.graph;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;

/**
 * Topological ordering by Kahn's algorithm (in-degree counting).
 *
 * <p>A target's in-degree is its number of unprocessed dependencies. Targets with in-degree 0 are
 * ready; removing one lowers the in-degree of its dependents. The ready set is a priority queue
 * ordered by name, so the result is always the lexicographically smallest valid order.
 */
public final class TopologicalSorter {

    private TopologicalSorter() {
    }

    /**
     * @return all targets, every target after all of its dependencies
     * @throws GraphException if the graph contains a cycle; {@link GraphException#cyclePath()} has the path
     */
    public static List<String> sort(DependencyGraph graph) {
        Map<String, Integer> inDegree = new HashMap<>();
        PriorityQueue<String> ready = new PriorityQueue<>();
        for (String target : graph.targets()) {
            int degree = graph.dependenciesOf(target).size();
            inDegree.put(target, degree);
            if (degree == 0) {
                ready.add(target);
            }
        }

        List<String> order = new ArrayList<>(graph.targets().size());
        while (!ready.isEmpty()) {
            String target = ready.poll();
            order.add(target);
            for (String dependent : graph.dependentsOf(target)) {
                int remaining = inDegree.merge(dependent, -1, Integer::sum);
                if (remaining == 0) {
                    ready.add(dependent);
                }
            }
        }

        if (order.size() < graph.targets().size()) {
            // Targets on a cycle never reach in-degree 0. Kahn only tells us that; ask the detector for the path.
            List<String> cycle = CycleDetector.findCycle(graph)
                    .orElseThrow(() -> new IllegalStateException("Topological sort stalled but no cycle was found"));
            throw new GraphException("Cyclic dependency detected: " + String.join(" -> ", cycle), cycle);
        }
        return List.copyOf(order);
    }
}
