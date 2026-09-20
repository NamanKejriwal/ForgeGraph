package com.forgegraph.plan;

import static com.forgegraph.plan.PlanAction.BUILD;
import static com.forgegraph.plan.PlanAction.SKIP;
import static com.forgegraph.plan.PlanTestSupport.actions;
import static com.forgegraph.plan.PlanTestSupport.all;
import static com.forgegraph.plan.PlanTestSupport.chain;
import static com.forgegraph.plan.PlanTestSupport.decision;
import static com.forgegraph.plan.PlanTestSupport.diamond;
import static com.forgegraph.plan.PlanTestSupport.disconnected;
import static com.forgegraph.plan.PlanTestSupport.expectedActions;
import static com.forgegraph.plan.PlanTestSupport.fingerprints;
import static com.forgegraph.plan.PlanTestSupport.plan;
import static com.forgegraph.plan.PlanTestSupport.with;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.forgegraph.cache.CacheLookup;
import com.forgegraph.graph.DependencyGraph;
import com.forgegraph.graph.GraphException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

class IncrementalPlannerTest {

    // ---- first build and unchanged project ----

    @Test
    void firstBuildWithNoCacheBuildsEverythingAndEachTargetSaysItHasNoPreviousBuild() {
        BuildPlan plan = plan(chain(), all(chain(), CacheLookup.NO_ENTRY));

        assertEquals(List.of("core", "model", "service", "cli"), plan.targetsToBuild());
        assertEquals(List.of(), plan.targetsToSkip());
        for (Decision decision : plan.decisions()) {
            assertEquals(BUILD, decision.action());
            assertEquals(Reason.NO_PREVIOUS_BUILD, decision.reason(), decision.target());
            assertEquals(List.of(), decision.causes());
        }
    }

    @Test
    void unchangedProjectSkipsEverything() {
        BuildPlan plan = plan(chain(), all(chain(), CacheLookup.HIT));

        assertEquals(List.of(), plan.targetsToBuild());
        assertEquals(List.of("core", "model", "service", "cli"), plan.targetsToSkip());
        for (Decision decision : plan.decisions()) {
            assertEquals(SKIP, decision.action());
            assertEquals(Reason.CACHE_HIT, decision.reason());
            assertEquals(List.of(), decision.causes());
        }
    }

    // ---- the scenario from the specification: core -> model -> service -> cli ----

    @Test
    void changeInMiddleOfChainRebuildsItAndEveryTransitiveDependentButNotUpstream() {
        // Only model's own fingerprint check failed; service and cli were HITs.
        BuildPlan plan = plan(chain(), with(chain(), "model", CacheLookup.FINGERPRINT_MISMATCH));

        assertEquals(expectedActions("core", SKIP, "model", BUILD, "service", BUILD, "cli", BUILD), actions(plan));
        assertEquals(Reason.CACHE_HIT, decision(plan, "core").reason());
        assertEquals(Reason.FINGERPRINT_CHANGED, decision(plan, "model").reason());
        assertEquals(Reason.DEPENDENCY_REBUILT, decision(plan, "service").reason());
        assertEquals(List.of("model"), decision(plan, "service").causes());
        assertEquals(Reason.DEPENDENCY_REBUILT, decision(plan, "cli").reason());
        assertEquals(List.of("service"), decision(plan, "cli").causes());
    }

    @Test
    void realisticFingerprintChangeMakesEveryDownstreamFingerprintMismatchButStillBlamesTheDependency() {
        // Fingerprints include dependency fingerprints, so the real engine reports MISMATCH for all three.
        BuildPlan plan = plan(chain(), with(chain(),
                "model", CacheLookup.FINGERPRINT_MISMATCH,
                "service", CacheLookup.FINGERPRINT_MISMATCH,
                "cli", CacheLookup.FINGERPRINT_MISMATCH));

        assertEquals(expectedActions("core", SKIP, "model", BUILD, "service", BUILD, "cli", BUILD), actions(plan));
        assertEquals(Reason.FINGERPRINT_CHANGED, decision(plan, "model").reason(), "the origin of the change");
        assertEquals(Reason.DEPENDENCY_REBUILT, decision(plan, "service").reason());
        assertEquals(List.of("model"), decision(plan, "service").causes());
        assertEquals(Reason.DEPENDENCY_REBUILT, decision(plan, "cli").reason());
        assertEquals(List.of("service"), decision(plan, "cli").causes());
    }

    @Test
    void changeInTheLastTargetRebuildsOnlyThatTarget() {
        BuildPlan plan = plan(chain(), with(chain(), "cli", CacheLookup.FINGERPRINT_MISMATCH));

        assertEquals(expectedActions("core", SKIP, "model", SKIP, "service", SKIP, "cli", BUILD), actions(plan));
        assertEquals(Reason.FINGERPRINT_CHANGED, decision(plan, "cli").reason());
    }

    @Test
    void changeInTheFirstTargetRebuildsEverything() {
        BuildPlan plan = plan(chain(), with(chain(), "core", CacheLookup.FINGERPRINT_MISMATCH));

        assertEquals(List.of("core", "model", "service", "cli"), plan.targetsToBuild());
        assertEquals(Reason.FINGERPRINT_CHANGED, decision(plan, "core").reason());
        assertEquals(List.of("core"), decision(plan, "model").causes());
    }

    // ---- missing artifact ----

    @Test
    void missingArtifactRebuildsTheTargetAndItsDependents() {
        BuildPlan plan = plan(chain(), with(chain(), "model", CacheLookup.ARTIFACT_MISSING));

        assertEquals(expectedActions("core", SKIP, "model", BUILD, "service", BUILD, "cli", BUILD), actions(plan));
        assertEquals(Reason.ARTIFACT_MISSING, decision(plan, "model").reason());
        assertEquals(Reason.DEPENDENCY_REBUILT, decision(plan, "service").reason());
        assertEquals(List.of("model"), decision(plan, "service").causes());
    }

    @Test
    void wipedArtifactsMakeEveryTargetReportItsOwnMissingArtifact() {
        BuildPlan plan = plan(chain(), all(chain(), CacheLookup.ARTIFACT_MISSING));

        for (Decision decision : plan.decisions()) {
            assertEquals(Reason.ARTIFACT_MISSING, decision.reason(), decision.target());
        }
    }

    // ---- propagation ----

    @Test
    void propagationReachesEveryLevelOfADeepChain() {
        Map<String, List<String>> deps = new HashMap<>();
        deps.put("t0", List.of());
        for (int i = 1; i <= 8; i++) {
            deps.put("t" + i, List.of("t" + (i - 1)));
        }
        DependencyGraph graph = new DependencyGraph(deps);

        BuildPlan plan = plan(graph, with(graph, "t3", CacheLookup.FINGERPRINT_MISMATCH));

        assertEquals(List.of("t0", "t1", "t2"), plan.targetsToSkip());
        assertEquals(List.of("t3", "t4", "t5", "t6", "t7", "t8"), plan.targetsToBuild());
        assertEquals(Reason.FINGERPRINT_CHANGED, decision(plan, "t3").reason());
        for (int i = 4; i <= 8; i++) {
            assertEquals(Reason.DEPENDENCY_REBUILT, decision(plan, "t" + i).reason());
            assertEquals(List.of("t" + (i - 1)), decision(plan, "t" + i).causes(), "cause of t" + i);
        }
    }

    @ParameterizedTest
    @EnumSource(value = CacheLookup.class, names = "HIT", mode = EnumSource.Mode.EXCLUDE)
    void everyKindOfMissPropagatesToDependents(CacheLookup miss) {
        BuildPlan plan = plan(chain(), with(chain(), "core", miss));

        assertEquals(List.of("core", "model", "service", "cli"), plan.targetsToBuild());
        assertEquals(Reason.DEPENDENCY_REBUILT, decision(plan, "model").reason());
    }

    // ---- diamond ----

    @Test
    void changeAtTheBaseOfADiamondRebuildsBothBranchesAndTheJoinOnce() {
        BuildPlan plan = plan(diamond(), with(diamond(), "base", CacheLookup.FINGERPRINT_MISMATCH));

        assertEquals(List.of("base", "left", "right", "top"), plan.targetsToBuild());
        assertEquals(4, plan.decisions().size(), "no target may be decided twice");
        assertEquals(List.of("base"), decision(plan, "left").causes());
        assertEquals(List.of("base"), decision(plan, "right").causes());
        assertEquals(List.of("left", "right"), decision(plan, "top").causes(), "both branches are causes, sorted");
    }

    @Test
    void changeInOneBranchOfADiamondLeavesTheOtherBranchAndBaseCached() {
        BuildPlan plan = plan(diamond(), with(diamond(), "left", CacheLookup.FINGERPRINT_MISMATCH));

        assertEquals(expectedActions("base", SKIP, "left", BUILD, "right", SKIP, "top", BUILD), actions(plan));
        assertEquals(List.of("left"), decision(plan, "top").causes(), "only the rebuilt branch is a cause");
    }

    @Test
    void changeInBothBranchesOfADiamondListsBothCausesOnTheJoin() {
        BuildPlan plan = plan(diamond(), with(diamond(),
                "left", CacheLookup.FINGERPRINT_MISMATCH, "right", CacheLookup.ARTIFACT_MISSING));

        assertEquals(List.of("left", "right", "top"), plan.targetsToBuild());
        assertEquals(List.of("left", "right"), decision(plan, "top").causes());
    }

    @Test
    void changeAtTheJoinOfADiamondRebuildsOnlyTheJoin() {
        BuildPlan plan = plan(diamond(), with(diamond(), "top", CacheLookup.FINGERPRINT_MISMATCH));

        assertEquals(List.of("top"), plan.targetsToBuild());
        assertEquals(Reason.FINGERPRINT_CHANGED, decision(plan, "top").reason(), "no dependency is rebuilt");
    }

    // ---- disconnected and mixed ----

    @Test
    void disconnectedTargetsAreDecidedIndependently() {
        DependencyGraph graph = disconnected();

        BuildPlan plan = plan(graph, with(graph,
                "a", CacheLookup.FINGERPRINT_MISMATCH, "c", CacheLookup.NO_ENTRY));

        assertEquals(expectedActions("a", BUILD, "b", SKIP, "c", BUILD), actions(plan));
        assertEquals(Reason.FINGERPRINT_CHANGED, decision(plan, "a").reason());
        assertEquals(Reason.CACHE_HIT, decision(plan, "b").reason());
        assertEquals(Reason.NO_PREVIOUS_BUILD, decision(plan, "c").reason());
    }

    @Test
    void mixedGraphRebuildsOnlyTheAffectedBranch() {
        // shared <- a1 <- a2   and   shared <- b1 <- b2   plus a separate island.
        DependencyGraph graph = new DependencyGraph(Map.of(
                "shared", List.of(),
                "a1", List.of("shared"), "a2", List.of("a1"),
                "b1", List.of("shared"), "b2", List.of("b1"),
                "island", List.of()));

        BuildPlan plan = plan(graph, with(graph, "b1", CacheLookup.FINGERPRINT_MISMATCH));

        // Both lists are in build order: dependencies first, ties broken by name.
        assertEquals(List.of("island", "shared", "a1", "a2"), plan.targetsToSkip());
        assertEquals(List.of("b1", "b2"), plan.targetsToBuild());
    }

    // ---- which reason wins ----

    @Test
    void aDependentWithNoPreviousBuildSaysSoEvenWhenItsDependencyIsRebuilt() {
        BuildPlan plan = plan(chain(), with(chain(),
                "model", CacheLookup.FINGERPRINT_MISMATCH, "service", CacheLookup.NO_ENTRY));

        assertEquals(Reason.NO_PREVIOUS_BUILD, decision(plan, "service").reason());
        assertEquals(List.of(), decision(plan, "service").causes());
    }

    @Test
    void aDependentWithAMissingArtifactSaysSoEvenWhenItsDependencyIsRebuilt() {
        BuildPlan plan = plan(chain(), with(chain(),
                "model", CacheLookup.FINGERPRINT_MISMATCH, "service", CacheLookup.ARTIFACT_MISSING));

        assertEquals(Reason.ARTIFACT_MISSING, decision(plan, "service").reason());
    }

    @Test
    void aFingerprintMismatchIsBlamedOnTheTargetOnlyWhenNoDependencyIsRebuilt() {
        // service's own sources changed; model is untouched.
        BuildPlan plan = plan(chain(), with(chain(), "service", CacheLookup.FINGERPRINT_MISMATCH));

        assertEquals(Reason.FINGERPRINT_CHANGED, decision(plan, "service").reason());
        assertEquals(List.of(), decision(plan, "service").causes());
        assertEquals(Reason.DEPENDENCY_REBUILT, decision(plan, "cli").reason());
    }

    // ---- every cache result, on its own ----

    @ParameterizedTest
    @EnumSource(CacheLookup.class)
    void eachCacheResultMapsToItsAction(CacheLookup lookup) {
        DependencyGraph single = new DependencyGraph(Map.of("only", List.of()));

        Decision decision = decision(plan(single, Map.of("only", lookup)), "only");

        switch (lookup) {
            case HIT -> {
                assertEquals(SKIP, decision.action());
                assertEquals(Reason.CACHE_HIT, decision.reason());
            }
            case NO_ENTRY -> {
                assertEquals(BUILD, decision.action());
                assertEquals(Reason.NO_PREVIOUS_BUILD, decision.reason());
            }
            case FINGERPRINT_MISMATCH -> {
                assertEquals(BUILD, decision.action());
                assertEquals(Reason.FINGERPRINT_CHANGED, decision.reason());
            }
            case ARTIFACT_MISSING -> {
                assertEquals(BUILD, decision.action());
                assertEquals(Reason.ARTIFACT_MISSING, decision.reason());
            }
        }
    }

    // ---- plan contents ----

    @Test
    void decisionsCarryTheCurrentFingerprints() {
        BuildPlan plan = plan(chain(), with(chain(), "model", CacheLookup.FINGERPRINT_MISMATCH));

        for (Decision decision : plan.decisions()) {
            assertEquals("fp-" + decision.target(), decision.fingerprint());
        }
    }

    @Test
    void planListsTargetsInBuildOrder() {
        BuildPlan plan = plan(diamond(), all(diamond(), CacheLookup.NO_ENTRY));

        assertEquals(List.of("base", "left", "right", "top"), plan.decisions().stream().map(Decision::target).toList());
    }

    @Test
    void emptyGraphGivesEmptyPlan() {
        BuildPlan plan = IncrementalPlanner.plan(new DependencyGraph(Map.of()), Map.of(), Map.of());

        assertEquals(List.of(), plan.decisions());
    }

    // ---- inputs are not modified ----

    @Test
    void plannerDoesNotModifyItsInputs() {
        DependencyGraph graph = chain();
        Map<String, CacheLookup> lookups = with(graph, "model", CacheLookup.FINGERPRINT_MISMATCH);
        Map<String, String> fingerprints = fingerprints(graph);
        Map<String, CacheLookup> lookupsBefore = new HashMap<>(lookups);
        Map<String, String> fingerprintsBefore = new HashMap<>(fingerprints);

        IncrementalPlanner.plan(graph, fingerprints, lookups);

        assertEquals(lookupsBefore, lookups);
        assertEquals(fingerprintsBefore, fingerprints);
    }

    @Test
    void plannerAcceptsImmutableInputs() {
        DependencyGraph graph = disconnected();

        BuildPlan plan = IncrementalPlanner.plan(
                graph,
                Map.of("a", "fa", "b", "fb", "c", "fc"),
                Map.of("a", CacheLookup.HIT, "b", CacheLookup.HIT, "c", CacheLookup.NO_ENTRY));

        assertEquals(List.of("c"), plan.targetsToBuild());
    }

    // ---- invalid inputs ----

    @Test
    void cyclicGraphCannotBePlanned() {
        DependencyGraph cyclic = new DependencyGraph(Map.of("a", List.of("b"), "b", List.of("c"), "c", List.of("a")));

        GraphException e = assertThrows(GraphException.class, () -> plan(cyclic, all(cyclic, CacheLookup.HIT)));

        assertEquals(List.of("a", "b", "c", "a"), e.cyclePath());
    }

    @Test
    void selfDependencyCannotBePlanned() {
        DependencyGraph selfLoop = new DependencyGraph(Map.of("a", List.of("a")));

        assertThrows(GraphException.class, () -> plan(selfLoop, all(selfLoop, CacheLookup.HIT)));
    }

    @Test
    void missingLookupIsRejectedRatherThanGuessed() {
        Map<String, CacheLookup> lookups = all(chain(), CacheLookup.HIT);
        lookups.remove("model");

        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> plan(chain(), lookups));

        assertTrue(e.getMessage().contains("cache lookups"), e.getMessage());
        assertTrue(e.getMessage().contains("missing: [model]"), e.getMessage());
    }

    @Test
    void lookupForUnknownTargetIsRejected() {
        Map<String, CacheLookup> lookups = all(chain(), CacheLookup.HIT);
        lookups.put("ghost", CacheLookup.HIT);

        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> plan(chain(), lookups));

        assertTrue(e.getMessage().contains("unknown: [ghost]"), e.getMessage());
    }

    @Test
    void missingOrExtraFingerprintsAreRejected() {
        Map<String, String> missing = fingerprints(chain());
        missing.remove("core");
        Map<String, String> extra = fingerprints(chain());
        extra.put("ghost", "fp");

        IllegalArgumentException e1 = assertThrows(IllegalArgumentException.class,
                () -> IncrementalPlanner.plan(chain(), missing, all(chain(), CacheLookup.HIT)));
        assertTrue(e1.getMessage().contains("fingerprints") && e1.getMessage().contains("missing: [core]"), e1.getMessage());
        assertThrows(IllegalArgumentException.class,
                () -> IncrementalPlanner.plan(chain(), extra, all(chain(), CacheLookup.HIT)));
    }

    @Test
    void nullLookupValueIsRejected() {
        Map<String, CacheLookup> lookups = all(chain(), CacheLookup.HIT);
        lookups.put("core", null);

        assertThrows(NullPointerException.class, () -> plan(chain(), lookups));
    }
}
