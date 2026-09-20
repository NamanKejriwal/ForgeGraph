package com.forgegraph.plan;

import static com.forgegraph.plan.PlanTestSupport.decision;
import static com.forgegraph.plan.PlanTestSupport.fingerprints;
import static com.forgegraph.plan.PlanTestSupport.plan;
import static com.forgegraph.plan.PlanTestSupport.randomDag;
import static com.forgegraph.plan.PlanTestSupport.randomDagEdges;
import static com.forgegraph.plan.PlanTestSupport.randomLookups;
import static com.forgegraph.plan.PlanTestSupport.shuffled;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.forgegraph.cache.CacheLookup;
import com.forgegraph.graph.DependencyGraph;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import org.junit.jupiter.api.Test;

/** Properties that must hold for every graph and every combination of cache results, checked on seeded random DAGs. */
class PlannerPropertiesTest {

    private static final int GRAPHS = 300;
    private static final int GRAPH_SIZE = 25;

    @Test
    void everyPlanSatisfiesTheSpecifiedInvariants() {
        int graphsWithBothActions = 0;
        for (long seed = 0; seed < GRAPHS; seed++) {
            DependencyGraph graph = randomDag(GRAPH_SIZE, seed);
            Map<String, CacheLookup> lookups = randomLookups(graph, seed * 31 + 7);

            BuildPlan plan = plan(graph, lookups);

            assertInvariants(graph, lookups, plan, "seed " + seed);
            if (!plan.targetsToBuild().isEmpty() && !plan.targetsToSkip().isEmpty()) {
                graphsWithBothActions++;
            }
        }
        assertTrue(graphsWithBothActions > GRAPHS / 2, "the random inputs must exercise mixed BUILD/SKIP plans");
    }

    @Test
    void everyTargetAppearsExactlyOnce() {
        for (long seed = 0; seed < GRAPHS; seed++) {
            DependencyGraph graph = randomDag(GRAPH_SIZE, seed);

            BuildPlan plan = plan(graph, randomLookups(graph, seed));

            List<String> decided = plan.decisions().stream().map(Decision::target).toList();
            assertEquals(graph.targets().size(), decided.size(), "seed " + seed);
            assertEquals(new TreeSet<>(graph.targets()), new TreeSet<>(decided), "seed " + seed);
            assertEquals(decided.size(), new HashSet<>(decided).size(), "duplicate decision, seed " + seed);
        }
    }

    @Test
    void everyBuildTargetsDependentsAreAlsoBuilt() {
        for (long seed = 0; seed < GRAPHS; seed++) {
            DependencyGraph graph = randomDag(GRAPH_SIZE, seed);
            BuildPlan plan = plan(graph, randomLookups(graph, seed * 13));

            for (String built : plan.targetsToBuild()) {
                for (String dependent : graph.transitiveDependentsOf(built)) {
                    assertEquals(PlanAction.BUILD, decision(plan, dependent).action(),
                            dependent + " depends on rebuilt " + built + ", seed " + seed);
                }
            }
        }
    }

    @Test
    void planIsIdenticalNoMatterHowTheInputsWereAssembled() {
        for (long seed = 0; seed < 100; seed++) {
            Map<String, List<String>> edges = randomDagEdges(GRAPH_SIZE, seed);
            DependencyGraph graph = new DependencyGraph(edges);
            Map<String, CacheLookup> lookups = randomLookups(graph, seed);
            BuildPlan expected = IncrementalPlanner.plan(graph, fingerprints(graph), lookups);

            // Graph, lookups and fingerprints rebuilt from differently ordered maps of different types.
            DependencyGraph reshuffledGraph = new DependencyGraph(shuffled(edges, seed + 1));
            Map<String, CacheLookup> reshuffledLookups = shuffled(lookups, seed + 2);
            Map<String, String> sortedFingerprints = new TreeMap<>(fingerprints(graph));
            Map<String, String> hashedFingerprints = new HashMap<>(fingerprints(graph));

            assertEquals(expected, IncrementalPlanner.plan(reshuffledGraph, sortedFingerprints, reshuffledLookups),
                    "seed " + seed);
            assertEquals(expected, IncrementalPlanner.plan(graph, hashedFingerprints, new TreeMap<>(lookups)),
                    "seed " + seed);
        }
    }

    @Test
    void sameInputsGiveTheSamePlanEveryTime() {
        DependencyGraph graph = randomDag(GRAPH_SIZE, 99);
        Map<String, CacheLookup> lookups = randomLookups(graph, 99);
        BuildPlan first = plan(graph, lookups);

        for (int i = 0; i < 50; i++) {
            assertEquals(first, plan(graph, lookups));
        }
    }

    @Test
    void differentCacheResultsCanGiveDifferentPlans() {
        // Guards against a planner that ignores its lookups: the determinism tests above would still pass.
        DependencyGraph graph = randomDag(GRAPH_SIZE, 5);
        Map<String, CacheLookup> allHits = new HashMap<>();
        graph.targets().forEach(target -> allHits.put(target, CacheLookup.HIT));
        Map<String, CacheLookup> oneMiss = new HashMap<>(allHits);
        oneMiss.put(graph.targets().get(0), CacheLookup.NO_ENTRY);

        assertNotEquals(plan(graph, allHits), plan(graph, oneMiss));
    }

    /**
     * Checks the plan against the rules directly, using {@code transitiveDependentsOf} as an independent oracle
     * for propagation instead of the planner's own breadth-first walk.
     */
    private static void assertInvariants(
            DependencyGraph graph, Map<String, CacheLookup> lookups, BuildPlan plan, String context) {
        // Oracle: rule 1 seeds plus everything reachable from them through the reverse index.
        Set<String> expectedBuilds = new HashSet<>();
        for (String target : graph.targets()) {
            if (lookups.get(target) != CacheLookup.HIT) {
                expectedBuilds.add(target);
                expectedBuilds.addAll(graph.transitiveDependentsOf(target));
            }
        }

        Map<String, Integer> position = new HashMap<>();
        for (int i = 0; i < plan.decisions().size(); i++) {
            position.put(plan.decisions().get(i).target(), i);
        }

        for (Decision decision : plan.decisions()) {
            String target = decision.target();
            String where = target + ", " + context;
            CacheLookup lookup = lookups.get(target);
            List<String> rebuiltDependencies = graph.dependenciesOf(target).stream()
                    .filter(dependency -> decision(plan, dependency).action() == PlanAction.BUILD)
                    .toList();

            // Exactly the expected set is built: nothing missed, nothing rebuilt unnecessarily.
            assertEquals(expectedBuilds.contains(target), decision.action() == PlanAction.BUILD, where);
            assertEquals("fp-" + target, decision.fingerprint(), where);

            // Build order.
            for (String dependency : graph.dependenciesOf(target)) {
                assertTrue(position.get(dependency) < position.get(target), dependency + " before " + where);
            }

            if (decision.action() == PlanAction.SKIP) {
                assertEquals(CacheLookup.HIT, lookup, where);
                assertEquals(Reason.CACHE_HIT, decision.reason(), where);
                assertEquals(List.of(), rebuiltDependencies, "a skipped target has no rebuilt dependency: " + where);
                continue;
            }

            // A BUILD target is justified: it missed the cache itself, or a direct dependency is rebuilt.
            assertTrue(lookup != CacheLookup.HIT || !rebuiltDependencies.isEmpty(), "unjustified BUILD: " + where);

            switch (decision.reason()) {
                case NO_PREVIOUS_BUILD -> assertEquals(CacheLookup.NO_ENTRY, lookup, where);
                case ARTIFACT_MISSING -> assertEquals(CacheLookup.ARTIFACT_MISSING, lookup, where);
                case FINGERPRINT_CHANGED -> {
                    assertEquals(CacheLookup.FINGERPRINT_MISMATCH, lookup, where);
                    assertEquals(List.of(), rebuiltDependencies, "would have been blamed on a dependency: " + where);
                }
                case DEPENDENCY_REBUILT -> {
                    assertNotEquals(CacheLookup.NO_ENTRY, lookup, where);
                    assertNotEquals(CacheLookup.ARTIFACT_MISSING, lookup, where);
                    assertEquals(rebuiltDependencies, decision.causes(), "causes are the rebuilt direct dependencies: " + where);
                }
                case CACHE_HIT -> throw new AssertionError("BUILD with reason CACHE_HIT: " + where);
            }
            if (decision.reason() != Reason.DEPENDENCY_REBUILT) {
                assertTrue(decision.causes().isEmpty(), where);
            }
            assertFalse(decision.causes().contains(target), where);
        }
    }
}
