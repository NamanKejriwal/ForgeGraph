package com.forgegraph.graph;

import static com.forgegraph.graph.GraphFixtures.cycle;
import static com.forgegraph.graph.GraphFixtures.diamond;
import static com.forgegraph.graph.GraphFixtures.disconnected;
import static com.forgegraph.graph.GraphFixtures.linear;
import static com.forgegraph.graph.GraphFixtures.selfLoop;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class DependencyGraphTest {

    // ---- forward / reverse lookup ----

    @Test
    void linearForwardAndReverseLookup() {
        DependencyGraph graph = linear();

        assertEquals(List.of("cli", "core", "model", "service"), graph.targets());
        assertEquals(List.of(), graph.dependenciesOf("core"));
        assertEquals(List.of("core"), graph.dependenciesOf("model"));
        assertEquals(List.of("model"), graph.dependenciesOf("service"));
        assertEquals(List.of("service"), graph.dependenciesOf("cli"));

        assertEquals(List.of("model"), graph.dependentsOf("core"));
        assertEquals(List.of("service"), graph.dependentsOf("model"));
        assertEquals(List.of("cli"), graph.dependentsOf("service"));
        assertEquals(List.of(), graph.dependentsOf("cli"));
    }

    @Test
    void diamondForwardAndReverseLookupAreSortedByName() {
        DependencyGraph graph = diamond();

        // 'top' declares [right, left]; lookups come back sorted.
        assertEquals(List.of("left", "right"), graph.dependenciesOf("top"));
        assertEquals(List.of("left", "right"), graph.dependentsOf("base"));
        assertEquals(List.of("top"), graph.dependentsOf("left"));
        assertEquals(List.of("top"), graph.dependentsOf("right"));
    }

    @Test
    void disconnectedTargetsHaveNoEdges() {
        DependencyGraph graph = disconnected();

        assertEquals(List.of("a", "b", "c"), graph.targets());
        for (String target : graph.targets()) {
            assertEquals(List.of(), graph.dependenciesOf(target));
            assertEquals(List.of(), graph.dependentsOf(target));
            assertEquals(List.of(), graph.transitiveDependentsOf(target));
        }
    }

    @Test
    void containsReportsMembership() {
        DependencyGraph graph = linear();

        assertTrue(graph.contains("core"));
        assertFalse(graph.contains("nope"));
    }

    @Test
    void emptyGraphIsValid() {
        DependencyGraph graph = new DependencyGraph(Map.of());

        assertEquals(List.of(), graph.targets());
    }

    // ---- transitive dependents ----

    @Test
    void transitiveDependentsOfLinearChain() {
        DependencyGraph graph = linear();

        assertEquals(List.of("cli", "model", "service"), graph.transitiveDependentsOf("core"));
        assertEquals(List.of("cli", "service"), graph.transitiveDependentsOf("model"));
        assertEquals(List.of("cli"), graph.transitiveDependentsOf("service"));
        assertEquals(List.of(), graph.transitiveDependentsOf("cli"));
    }

    @Test
    void transitiveDependentsHaveNoDuplicatesWhenPathsConverge() {
        // base reaches 'top' through both 'left' and 'right'.
        assertEquals(List.of("left", "right", "top"), diamond().transitiveDependentsOf("base"));
        assertEquals(List.of("top"), diamond().transitiveDependentsOf("left"));
    }

    @Test
    void transitiveDependentsExcludeTheTargetItselfAndTerminateOnCycles() {
        assertEquals(List.of("b", "c"), cycle().transitiveDependentsOf("a"));
        assertEquals(List.of(), selfLoop().transitiveDependentsOf("a"));
    }

    @Test
    void transitiveDependentsAreDeterministicRegardlessOfInsertionOrder() {
        Map<String, List<String>> forward = new LinkedHashMap<>();
        forward.put("z", List.of("m"));
        forward.put("m", List.of("a"));
        forward.put("a", List.of());
        forward.put("k", List.of("a"));

        Map<String, List<String>> reversed = new LinkedHashMap<>();
        List<String> keys = new ArrayList<>(forward.keySet());
        Collections.reverse(keys);
        keys.forEach(key -> reversed.put(key, forward.get(key)));

        assertEquals(
                new DependencyGraph(forward).transitiveDependentsOf("a"),
                new DependencyGraph(reversed).transitiveDependentsOf("a"));
        assertEquals(List.of("k", "m", "z"), new DependencyGraph(forward).transitiveDependentsOf("a"));
    }

    // ---- transitive dependencies ----

    @Test
    void transitiveDependenciesOfLinearChain() {
        DependencyGraph graph = linear();

        assertEquals(List.of("core", "model", "service"), graph.transitiveDependenciesOf("cli"));
        assertEquals(List.of("core", "model"), graph.transitiveDependenciesOf("service"));
        assertEquals(List.of("core"), graph.transitiveDependenciesOf("model"));
        assertEquals(List.of(), graph.transitiveDependenciesOf("core"));
    }

    @Test
    void transitiveDependenciesHaveNoDuplicatesWhenPathsConverge() {
        // top reaches base through both left and right.
        assertEquals(List.of("base", "left", "right"), diamond().transitiveDependenciesOf("top"));
        assertEquals(List.of("base"), diamond().transitiveDependenciesOf("left"));
        assertEquals(List.of(), diamond().transitiveDependenciesOf("base"));
    }

    @Test
    void disconnectedTargetsHaveNoTransitiveDependencies() {
        for (String target : disconnected().targets()) {
            assertEquals(List.of(), disconnected().transitiveDependenciesOf(target));
        }
    }

    @Test
    void transitiveDependenciesExcludeTheTargetItselfAndTerminateOnCycles() {
        assertEquals(List.of("b", "c"), cycle().transitiveDependenciesOf("a"));
        assertEquals(List.of(), selfLoop().transitiveDependenciesOf("a"));
    }

    @Test
    void transitiveDependenciesAreDeterministicRegardlessOfInsertionOrder() {
        Map<String, List<String>> forward = new LinkedHashMap<>();
        forward.put("z", List.of("m", "k"));
        forward.put("m", List.of("a"));
        forward.put("k", List.of("a"));
        forward.put("a", List.of());

        Map<String, List<String>> reversed = new LinkedHashMap<>();
        List<String> keys = new ArrayList<>(forward.keySet());
        Collections.reverse(keys);
        keys.forEach(key -> reversed.put(key, forward.get(key)));

        assertEquals(List.of("a", "k", "m"), new DependencyGraph(forward).transitiveDependenciesOf("z"));
        assertEquals(new DependencyGraph(forward).transitiveDependenciesOf("z"),
                new DependencyGraph(reversed).transitiveDependenciesOf("z"));
    }

    @Test
    void transitiveDependenciesAreTheMirrorImageOfTransitiveDependents() {
        DependencyGraph graph = diamond();
        for (String a : graph.targets()) {
            for (String b : graph.targets()) {
                assertEquals(
                        graph.transitiveDependenciesOf(a).contains(b),
                        graph.transitiveDependentsOf(b).contains(a),
                        a + " depends on " + b);
            }
        }
    }

    // ---- construction rules ----

    @Test
    void duplicateDependencyEntriesAreCollapsed() {
        DependencyGraph graph = new DependencyGraph(Map.of("a", List.of("b", "b", "b"), "b", List.of()));

        assertEquals(List.of("b"), graph.dependenciesOf("a"));
        assertEquals(List.of("a"), graph.dependentsOf("b"));
    }

    @Test
    void unknownDependencyIsRejectedAtConstruction() {
        GraphException e = assertThrows(
                GraphException.class, () -> new DependencyGraph(Map.of("a", List.of("ghost"))));

        assertTrue(e.getMessage().contains("Unknown target 'ghost'"), e.getMessage());
        assertTrue(e.getMessage().contains("'a'"), e.getMessage());
    }

    @Test
    void cyclicGraphsCanBeConstructed() {
        assertEquals(List.of("b"), cycle().dependenciesOf("a"));
        assertEquals(List.of("a"), selfLoop().dependenciesOf("a"));
    }

    @Test
    void queriesOnUnknownTargetsAreRejected() {
        DependencyGraph graph = linear();

        assertThrows(GraphException.class, () -> graph.dependenciesOf("ghost"));
        assertThrows(GraphException.class, () -> graph.dependentsOf("ghost"));
        assertThrows(GraphException.class, () -> graph.transitiveDependentsOf("ghost"));
        assertThrows(GraphException.class, () -> graph.transitiveDependenciesOf("ghost"));
    }

    @Test
    void graphIsNotAffectedByLaterChangesToTheInputMap() {
        Map<String, List<String>> input = new HashMap<>();
        input.put("a", new ArrayList<>(List.of("b")));
        input.put("b", new ArrayList<>());
        DependencyGraph graph = new DependencyGraph(input);

        input.get("a").add("b2");
        input.put("c", List.of());

        assertEquals(List.of("b"), graph.dependenciesOf("a"));
        assertEquals(List.of("a", "b"), graph.targets());
    }

    @Test
    void returnedListsAreImmutable() {
        DependencyGraph graph = diamond();

        assertThrows(UnsupportedOperationException.class, () -> graph.targets().add("x"));
        assertThrows(UnsupportedOperationException.class, () -> graph.dependenciesOf("top").add("x"));
        assertThrows(UnsupportedOperationException.class, () -> graph.dependentsOf("base").add("x"));
        assertThrows(UnsupportedOperationException.class, () -> graph.transitiveDependentsOf("base").add("x"));
        assertThrows(UnsupportedOperationException.class, () -> graph.transitiveDependenciesOf("top").add("x"));
    }
}
