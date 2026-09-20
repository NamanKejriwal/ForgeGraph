package com.forgegraph.plan;

import com.forgegraph.cache.CacheLookup;
import com.forgegraph.graph.DependencyGraph;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.TreeMap;

/** Shared graph and lookup builders for the planner tests. Edge {@code a -> b} means "a depends on b". */
final class PlanTestSupport {

    private PlanTestSupport() {
    }

    /** cli -> service -> model -> core. */
    static DependencyGraph chain() {
        return new DependencyGraph(Map.of(
                "core", List.of(),
                "model", List.of("core"),
                "service", List.of("model"),
                "cli", List.of("service")));
    }

    /** top -> {left, right} -> base. */
    static DependencyGraph diamond() {
        return new DependencyGraph(Map.of(
                "base", List.of(),
                "left", List.of("base"),
                "right", List.of("base"),
                "top", List.of("left", "right")));
    }

    static DependencyGraph disconnected() {
        return new DependencyGraph(Map.of("a", List.of(), "b", List.of(), "c", List.of()));
    }

    /** Every target of {@code graph} mapped to {@code lookup}. */
    static Map<String, CacheLookup> all(DependencyGraph graph, CacheLookup lookup) {
        Map<String, CacheLookup> lookups = new HashMap<>();
        graph.targets().forEach(target -> lookups.put(target, lookup));
        return lookups;
    }

    /** All HITs, except the given targets which get the given results: {@code with(graph, "model", MISMATCH, ...)}. */
    static Map<String, CacheLookup> with(DependencyGraph graph, Object... targetAndLookupPairs) {
        Map<String, CacheLookup> lookups = all(graph, CacheLookup.HIT);
        for (int i = 0; i < targetAndLookupPairs.length; i += 2) {
            lookups.put((String) targetAndLookupPairs[i], (CacheLookup) targetAndLookupPairs[i + 1]);
        }
        return lookups;
    }

    static Map<String, String> fingerprints(DependencyGraph graph) {
        Map<String, String> fingerprints = new HashMap<>();
        graph.targets().forEach(target -> fingerprints.put(target, "fp-" + target));
        return fingerprints;
    }

    static BuildPlan plan(DependencyGraph graph, Map<String, CacheLookup> lookups) {
        return IncrementalPlanner.plan(graph, fingerprints(graph), lookups);
    }

    static Decision decision(BuildPlan plan, String target) {
        return plan.decisionFor(target).orElseThrow(() -> new AssertionError("no decision for " + target));
    }

    /** target -> action, sorted by target, for compact comparisons. */
    static Map<String, PlanAction> actions(BuildPlan plan) {
        Map<String, PlanAction> actions = new TreeMap<>();
        plan.decisions().forEach(decision -> actions.put(decision.target(), decision.action()));
        return actions;
    }

    static Map<String, PlanAction> expectedActions(Object... targetAndActionPairs) {
        Map<String, PlanAction> expected = new TreeMap<>();
        for (int i = 0; i < targetAndActionPairs.length; i += 2) {
            expected.put((String) targetAndActionPairs[i], (PlanAction) targetAndActionPairs[i + 1]);
        }
        return expected;
    }

    /** A reproducible DAG: target i may depend on any earlier target, so edges never point forward. */
    static Map<String, List<String>> randomDagEdges(int size, long seed) {
        Random random = new Random(seed);
        Map<String, List<String>> edges = new LinkedHashMap<>();
        for (int i = 0; i < size; i++) {
            List<String> dependencies = new ArrayList<>();
            for (int j = 0; j < i; j++) {
                if (random.nextInt(5) == 0) {
                    dependencies.add(name(j));
                }
            }
            edges.put(name(i), dependencies);
        }
        return edges;
    }

    static DependencyGraph randomDag(int size, long seed) {
        return new DependencyGraph(randomDagEdges(size, seed));
    }

    /** Mostly HITs with a sprinkling of every kind of miss, reproducible from {@code seed}. */
    static Map<String, CacheLookup> randomLookups(DependencyGraph graph, long seed) {
        Random random = new Random(seed);
        Map<String, CacheLookup> lookups = new HashMap<>();
        for (String target : graph.targets()) {
            int roll = random.nextInt(100);
            CacheLookup lookup = roll < 75
                    ? CacheLookup.HIT
                    : roll < 85 ? CacheLookup.FINGERPRINT_MISMATCH
                    : roll < 93 ? CacheLookup.ARTIFACT_MISSING
                    : CacheLookup.NO_ENTRY;
            lookups.put(target, lookup);
        }
        return lookups;
    }

    /** The same mapping with its entries inserted in a different, seed-dependent order. */
    static <V> Map<String, V> shuffled(Map<String, V> map, long seed) {
        List<String> keys = new ArrayList<>(map.keySet());
        Collections.shuffle(keys, new Random(seed));
        Map<String, V> shuffled = new LinkedHashMap<>();
        keys.forEach(key -> shuffled.put(key, map.get(key)));
        return shuffled;
    }

    private static String name(int index) {
        return String.format("t%02d", index);
    }
}
