package com.forgegraph.graph;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Small hand-built graphs shared by the graph tests. Edge {@code a -> b} means "a depends on b".
 * {@code Map.of} iteration order varies between JVM runs, which also exercises order-independence.
 */
final class GraphFixtures {

    private GraphFixtures() {
    }

    /** cli -> service -> model -> core. */
    static DependencyGraph linear() {
        return new DependencyGraph(Map.of(
                "core", List.of(),
                "model", List.of("core"),
                "service", List.of("model"),
                "cli", List.of("service")));
    }

    /** Three targets with no edges. */
    static DependencyGraph disconnected() {
        return new DependencyGraph(Map.of("c", List.of(), "a", List.of(), "b", List.of()));
    }

    /** top -> {left, right} -> base. The dependencies of 'top' are deliberately declared out of order. */
    static DependencyGraph diamond() {
        return new DependencyGraph(Map.of(
                "base", List.of(),
                "left", List.of("base"),
                "right", List.of("base"),
                "top", List.of("right", "left")));
    }

    /** a -> a. */
    static DependencyGraph selfLoop() {
        return new DependencyGraph(Map.of("a", List.of("a")));
    }

    /** a -> b -> c -> a. */
    static DependencyGraph cycle() {
        return new DependencyGraph(Map.of(
                "a", List.of("b"),
                "b", List.of("c"),
                "c", List.of("a")));
    }

    /** Asserts {@code order} contains every target exactly once and each target comes after its dependencies. */
    static void assertValidTopologicalOrder(DependencyGraph graph, List<String> order) {
        assertEquals(graph.targets().size(), order.size(), "order must list every target once");
        assertEquals(new HashSet<>(graph.targets()), new HashSet<>(order), "order must contain exactly the targets");

        Map<String, Integer> position = new HashMap<>();
        for (int i = 0; i < order.size(); i++) {
            position.put(order.get(i), i);
        }
        for (String target : graph.targets()) {
            for (String dependency : graph.dependenciesOf(target)) {
                assertTrue(
                        position.get(dependency) < position.get(target),
                        () -> dependency + " must come before " + target + " in " + order);
            }
        }
    }

    /** Asserts consecutive elements of {@code cycle} are real dependency edges and the path is closed. */
    static void assertIsRealCycle(DependencyGraph graph, List<String> cycle) {
        assertTrue(cycle.size() >= 2, "a cycle has at least two entries (a self-loop is [a, a])");
        assertEquals(cycle.get(0), cycle.get(cycle.size() - 1), "cycle must be closed");
        Set<String> nodes = new HashSet<>(cycle.subList(0, cycle.size() - 1));
        assertEquals(cycle.size() - 1, nodes.size(), "cycle must not repeat a node before closing");
        for (int i = 0; i + 1 < cycle.size(); i++) {
            String from = cycle.get(i);
            String to = cycle.get(i + 1);
            assertTrue(graph.dependenciesOf(from).contains(to), () -> from + " does not depend on " + to);
        }
    }
}
