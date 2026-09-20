package com.forgegraph.plan;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

class PlanModelTest {

    private static Decision skip(String target) {
        return new Decision(target, PlanAction.SKIP, Reason.CACHE_HIT, "fp-" + target, List.of());
    }

    private static Decision build(String target, Reason reason) {
        return new Decision(target, PlanAction.BUILD, reason, "fp-" + target, List.of());
    }

    // ---- Decision ----

    @Test
    void decisionsOfEveryValidShapeAreAccepted() {
        skip("a");
        build("a", Reason.NO_PREVIOUS_BUILD);
        build("a", Reason.FINGERPRINT_CHANGED);
        build("a", Reason.ARTIFACT_MISSING);
        new Decision("a", PlanAction.BUILD, Reason.DEPENDENCY_REBUILT, "fp", List.of("x", "y"));
    }

    @Test
    void skipMustHaveReasonCacheHitAndBuildMustNot() {
        assertThrows(IllegalArgumentException.class,
                () -> new Decision("a", PlanAction.SKIP, Reason.FINGERPRINT_CHANGED, "fp", List.of()));
        assertThrows(IllegalArgumentException.class,
                () -> new Decision("a", PlanAction.BUILD, Reason.CACHE_HIT, "fp", List.of()));
    }

    @Test
    void causesAreRequiredExactlyForDependencyRebuilt() {
        assertThrows(IllegalArgumentException.class,
                () -> new Decision("a", PlanAction.BUILD, Reason.DEPENDENCY_REBUILT, "fp", List.of()));
        assertThrows(IllegalArgumentException.class,
                () -> new Decision("a", PlanAction.BUILD, Reason.NO_PREVIOUS_BUILD, "fp", List.of("x")));
        assertThrows(IllegalArgumentException.class,
                () -> new Decision("a", PlanAction.SKIP, Reason.CACHE_HIT, "fp", List.of("x")));
    }

    @Test
    void blankTargetOrFingerprintIsRejected() {
        assertThrows(IllegalArgumentException.class,
                () -> new Decision(" ", PlanAction.SKIP, Reason.CACHE_HIT, "fp", List.of()));
        assertThrows(IllegalArgumentException.class,
                () -> new Decision("a", PlanAction.SKIP, Reason.CACHE_HIT, "", List.of()));
        assertThrows(IllegalArgumentException.class,
                () -> new Decision("a", PlanAction.SKIP, Reason.CACHE_HIT, null, List.of()));
    }

    @Test
    void decisionCausesAreCopiedAndImmutable() {
        List<String> causes = new ArrayList<>(List.of("x"));
        Decision decision = new Decision("a", PlanAction.BUILD, Reason.DEPENDENCY_REBUILT, "fp", causes);

        causes.add("y");

        assertEquals(List.of("x"), decision.causes());
        assertThrows(UnsupportedOperationException.class, () -> decision.causes().add("z"));
    }

    // ---- BuildPlan ----

    @Test
    void aTargetCanAppearOnlyOnceInAPlan() {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> new BuildPlan(List.of(skip("a"), skip("b"), build("a", Reason.NO_PREVIOUS_BUILD))));

        assertTrue(e.getMessage().contains("'a'"), e.getMessage());
    }

    @Test
    void planKeepsTheGivenOrderAndSplitsByAction() {
        BuildPlan plan = new BuildPlan(List.of(
                skip("core"), build("model", Reason.FINGERPRINT_CHANGED), skip("util"), build("cli", Reason.ARTIFACT_MISSING)));

        assertEquals(List.of("core", "model", "util", "cli"), plan.decisions().stream().map(Decision::target).toList());
        assertEquals(List.of("model", "cli"), plan.targetsToBuild());
        assertEquals(List.of("core", "util"), plan.targetsToSkip());
    }

    @Test
    void decisionForFindsATargetOrReturnsEmpty() {
        BuildPlan plan = new BuildPlan(List.of(skip("core"), build("model", Reason.NO_PREVIOUS_BUILD)));

        assertEquals(Optional.of(build("model", Reason.NO_PREVIOUS_BUILD)), plan.decisionFor("model"));
        assertEquals(Optional.empty(), plan.decisionFor("ghost"));
    }

    @Test
    void planIsImmutable() {
        List<Decision> decisions = new ArrayList<>(List.of(skip("a")));
        BuildPlan plan = new BuildPlan(decisions);

        decisions.add(skip("b"));

        assertEquals(1, plan.decisions().size());
        assertThrows(UnsupportedOperationException.class, () -> plan.decisions().add(skip("c")));
    }

    @Test
    void emptyPlanIsValid() {
        BuildPlan plan = new BuildPlan(List.of());

        assertEquals(List.of(), plan.targetsToBuild());
        assertEquals(List.of(), plan.targetsToSkip());
    }
}
