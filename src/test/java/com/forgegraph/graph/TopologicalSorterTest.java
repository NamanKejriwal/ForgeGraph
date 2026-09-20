package com.forgegraph.graph;

import static com.forgegraph.graph.GraphFixtures.assertValidTopologicalOrder;
import static com.forgegraph.graph.GraphFixtures.cycle;
import static com.forgegraph.graph.GraphFixtures.diamond;
import static com.forgegraph.graph.GraphFixtures.disconnected;
import static com.forgegraph.graph.GraphFixtures.linear;
import static com.forgegraph.graph.GraphFixtures.selfLoop;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import org.junit.jupiter.api.Test;

class TopologicalSorterTest {

    // ---- shapes ----

    @Test
    void linearChainOrdersDependenciesFirst() {
        assertEquals(List.of("core", "model", "service", "cli"), TopologicalSorter.sort(linear()));
    }

    @Test
    void disconnectedTargetsComeOutInNameOrder() {
        assertEquals(List.of("a", "b", "c"), TopologicalSorter.sort(disconnected()));
    }

    @Test
    void diamondPutsSharedBaseFirstAndJoinLast() {
        assertEquals(List.of("base", "left", "right", "top"), TopologicalSorter.sort(diamond()));
    }

    @Test
    void emptyGraphSortsToEmptyList() {
        assertEquals(List.of(), TopologicalSorter.sort(new DependencyGraph(Map.of())));
    }

    @Test
    void tiesAreBrokenByTakingTheSmallestReadyName() {
        // b and c are ready first; 'a' becomes ready only after b. Smallest-ready-first gives b, a, c.
        DependencyGraph graph = new DependencyGraph(Map.of(
                "a", List.of("b"),
                "b", List.of(),
                "c", List.of()));

        assertEquals(List.of("b", "a", "c"), TopologicalSorter.sort(graph));
    }

    // ---- ordering guarantee ----

    @Test
    void everyDependencyPrecedesItsDependent() {
        for (DependencyGraph graph : List.of(linear(), disconnected(), diamond())) {
            assertValidTopologicalOrder(graph, TopologicalSorter.sort(graph));
        }
    }

    @Test
    void largeRandomDagIsOrderedCorrectly() {
        DependencyGraph graph = randomDag(60, new Random(42), new Random(7));

        assertValidTopologicalOrder(graph, TopologicalSorter.sort(graph));
    }

    // ---- determinism ----

    @Test
    void outputIsIdenticalAcrossRepeatedCalls() {
        DependencyGraph graph = diamond();

        assertEquals(TopologicalSorter.sort(graph), TopologicalSorter.sort(graph));
    }

    @Test
    void outputDoesNotDependOnInputInsertionOrder() {
        DependencyGraph shuffledOne = randomDag(60, new Random(42), new Random(1));
        DependencyGraph shuffledTwo = randomDag(60, new Random(42), new Random(2));

        // Same DAG, different HashMap/LinkedHashMap insertion orders.
        assertEquals(TopologicalSorter.sort(shuffledOne), TopologicalSorter.sort(shuffledTwo));
    }

    // ---- cycles ----

    @Test
    void rejectsSelfLoop() {
        GraphException e = assertThrows(GraphException.class, () -> TopologicalSorter.sort(selfLoop()));

        assertEquals(List.of("a", "a"), e.cyclePath());
        assertTrue(e.getMessage().contains("a -> a"), e.getMessage());
    }

    @Test
    void rejectsMultiNodeCycleAndReportsExactPath() {
        GraphException e = assertThrows(GraphException.class, () -> TopologicalSorter.sort(cycle()));

        assertEquals(List.of("a", "b", "c", "a"), e.cyclePath());
        assertTrue(e.getMessage().contains("Cyclic dependency detected: a -> b -> c -> a"), e.getMessage());
    }

    @Test
    void rejectsCycleEvenWhenTheRestOfTheGraphIsAcyclic() {
        DependencyGraph graph = new DependencyGraph(Map.of(
                "core", List.of(),
                "app", List.of("core", "x"),
                "x", List.of("y"),
                "y", List.of("x")));

        GraphException e = assertThrows(GraphException.class, () -> TopologicalSorter.sort(graph));

        assertEquals(List.of("x", "y", "x"), e.cyclePath());
    }

    // ---- helpers ----

    /**
     * A reproducible DAG: target i may depend on any target j &lt; i, so edges never point forward.
     * {@code shape} fixes the edges; {@code shuffle} only changes the order entries are inserted in the map.
     */
    private static DependencyGraph randomDag(int size, Random shape, Random shuffle) {
        List<String> names = new ArrayList<>();
        for (int i = 0; i < size; i++) {
            names.add(String.format("t%02d", i));
        }
        Map<String, List<String>> edges = new LinkedHashMap<>();
        for (int i = 0; i < size; i++) {
            List<String> dependencies = new ArrayList<>();
            for (int j = 0; j < i; j++) {
                if (shape.nextInt(6) == 0) {
                    dependencies.add(names.get(j));
                }
            }
            edges.put(names.get(i), dependencies);
        }

        List<String> insertionOrder = new ArrayList<>(names);
        Collections.shuffle(insertionOrder, shuffle);
        Map<String, List<String>> shuffled = new LinkedHashMap<>();
        insertionOrder.forEach(name -> shuffled.put(name, edges.get(name)));
        return new DependencyGraph(shuffled);
    }
}
