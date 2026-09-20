package com.forgegraph.graph;

import static com.forgegraph.graph.GraphFixtures.assertIsRealCycle;
import static com.forgegraph.graph.GraphFixtures.cycle;
import static com.forgegraph.graph.GraphFixtures.diamond;
import static com.forgegraph.graph.GraphFixtures.disconnected;
import static com.forgegraph.graph.GraphFixtures.linear;
import static com.forgegraph.graph.GraphFixtures.selfLoop;
import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

class CycleDetectorTest {

    // ---- acyclic graphs ----

    @Test
    void acyclicGraphsHaveNoCycle() {
        assertEquals(Optional.empty(), CycleDetector.findCycle(linear()));
        assertEquals(Optional.empty(), CycleDetector.findCycle(disconnected()));
        assertEquals(Optional.empty(), CycleDetector.findCycle(diamond()));
        assertEquals(Optional.empty(), CycleDetector.findCycle(new DependencyGraph(Map.of())));
    }

    @Test
    void sharedDependencyIsNotMistakenForACycle() {
        // 'base' is reached twice (via left and right); the second visit finds it BLACK, not GRAY.
        assertEquals(Optional.empty(), CycleDetector.findCycle(diamond()));
    }

    // ---- exact cycle paths ----

    @Test
    void detectsSelfLoop() {
        assertEquals(Optional.of(List.of("a", "a")), CycleDetector.findCycle(selfLoop()));
    }

    @Test
    void detectsTwoNodeCycle() {
        DependencyGraph graph = new DependencyGraph(Map.of("a", List.of("b"), "b", List.of("a")));

        assertEquals(Optional.of(List.of("a", "b", "a")), CycleDetector.findCycle(graph));
    }

    @Test
    void reportsExactPathOfMultiNodeCycle() {
        assertEquals(Optional.of(List.of("a", "b", "c", "a")), CycleDetector.findCycle(cycle()));
    }

    @Test
    void cyclePathExcludesNodesThatOnlyLeadIntoTheCycle() {
        // app -> b -> c -> d -> b. DFS enters via 'app', but 'app' is not part of the cycle.
        DependencyGraph graph = new DependencyGraph(Map.of(
                "app", List.of("b"),
                "b", List.of("c"),
                "c", List.of("d"),
                "d", List.of("b")));

        List<String> found = CycleDetector.findCycle(graph).orElseThrow();

        assertEquals(List.of("b", "c", "d", "b"), found);
        assertIsRealCycle(graph, found);
    }

    @Test
    void findsCycleHiddenBehindAcyclicPrefixAndSideBranches() {
        // a -> {b, c}; b -> d; c -> d; d -> e; e -> c   (cycle c -> d -> e -> c)
        DependencyGraph graph = new DependencyGraph(Map.of(
                "a", List.of("b", "c"),
                "b", List.of("d"),
                "c", List.of("d"),
                "d", List.of("e"),
                "e", List.of("c")));

        List<String> found = CycleDetector.findCycle(graph).orElseThrow();

        // DFS enters the cycle via b -> d, so the cycle is reported starting at d.
        assertEquals(List.of("d", "e", "c", "d"), found);
        assertIsRealCycle(graph, found);
    }

    @Test
    void reportedCycleIsAlwaysAGenuineCycle() {
        for (DependencyGraph graph : List.of(selfLoop(), cycle())) {
            assertIsRealCycle(graph, CycleDetector.findCycle(graph).orElseThrow());
        }
    }

    // ---- determinism ----

    @Test
    void whenSeveralCyclesExistTheFirstInNameOrderIsReported() {
        DependencyGraph graph = new DependencyGraph(Map.of(
                "c", List.of("d"),
                "d", List.of("c"),
                "a", List.of("b"),
                "b", List.of("a")));

        assertEquals(Optional.of(List.of("a", "b", "a")), CycleDetector.findCycle(graph));
    }

    @Test
    void resultDoesNotDependOnInputOrderOrRepetition() {
        Map<String, List<String>> forward = new LinkedHashMap<>();
        forward.put("x", List.of("y"));
        forward.put("y", List.of("z"));
        forward.put("z", List.of("x"));
        Map<String, List<String>> backward = new LinkedHashMap<>();
        backward.put("z", List.of("x"));
        backward.put("y", List.of("z"));
        backward.put("x", List.of("y"));

        Optional<List<String>> first = CycleDetector.findCycle(new DependencyGraph(forward));

        assertEquals(Optional.of(List.of("x", "y", "z", "x")), first);
        assertEquals(first, CycleDetector.findCycle(new DependencyGraph(backward)));
        assertEquals(first, CycleDetector.findCycle(new DependencyGraph(forward)));
    }
}
