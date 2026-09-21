package com.forgegraph.explain;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.forgegraph.cache.CacheLookup;
import com.forgegraph.exec.TaskState;
import com.forgegraph.graph.DependencyGraph;
import com.forgegraph.plan.BuildPlan;
import com.forgegraph.plan.Decision;
import com.forgegraph.plan.IncrementalPlanner;
import com.forgegraph.plan.PlanAction;
import com.forgegraph.plan.Reason;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** The wording of every explanation, checked line for line. */
class ExplainerTest {

    // ---- helpers ----

    private static Decision skip(String target) {
        return new Decision(target, PlanAction.SKIP, Reason.CACHE_HIT, "fp", List.of());
    }

    private static Decision build(String target, Reason reason) {
        return new Decision(target, PlanAction.BUILD, reason, "fp", List.of());
    }

    private static Decision rebuiltBecause(String target, String... causes) {
        return new Decision(target, PlanAction.BUILD, Reason.DEPENDENCY_REBUILT, "fp", List.of(causes));
    }

    private static TargetReport skipped(String target) {
        return new TargetReport(target, skip(target), TaskState.SKIPPED, List.of(), "", "");
    }

    private static TargetReport rebuilt(Decision decision) {
        return new TargetReport(decision.target(), decision, TaskState.SUCCESS, List.of(), "", "");
    }

    private static TargetReport failed(String target, String failure, String diagnostics) {
        return new TargetReport(target, build(target, Reason.FINGERPRINT_CHANGED), TaskState.FAILED, List.of(), failure, diagnostics);
    }

    private static TargetReport blocked(String target, String... blockers) {
        return new TargetReport(target, build(target, Reason.NO_PREVIOUS_BUILD), TaskState.BLOCKED, List.of(blockers), "", "");
    }

    private static String reasonOf(TargetReport report) {
        return Explainer.reason(report, Map.of(report.target(), report));
    }

    // ---- why a target was rebuilt or skipped ----

    @Test
    void aCacheHitIsSkippedWithItsReason() {
        assertEquals("fingerprint unchanged (cache hit)", reasonOf(skipped("core")));
    }

    @Test
    void eachReasonForRebuildingHasItsOwnWording() {
        assertEquals("no previous build", reasonOf(rebuilt(build("a", Reason.NO_PREVIOUS_BUILD))));
        assertEquals("source fingerprint changed (sources or compiler flags)",
                reasonOf(rebuilt(build("a", Reason.FINGERPRINT_CHANGED))));
        assertEquals("cached artifact missing or invalid", reasonOf(rebuilt(build("a", Reason.ARTIFACT_MISSING))));
        assertEquals("dependency [model] was rebuilt", reasonOf(rebuilt(rebuiltBecause("service", "model"))));
    }

    @Test
    void severalRebuiltDependenciesAreListedTogether() {
        assertEquals("dependencies [left, right] were rebuilt", reasonOf(rebuilt(rebuiltBecause("top", "left", "right"))));
    }

    @Test
    void theFiveReasonsAreAllDistinguishable() {
        List<String> reasons = List.of(
                reasonOf(skipped("a")),
                reasonOf(rebuilt(build("a", Reason.NO_PREVIOUS_BUILD))),
                reasonOf(rebuilt(build("a", Reason.FINGERPRINT_CHANGED))),
                reasonOf(rebuilt(build("a", Reason.ARTIFACT_MISSING))),
                reasonOf(rebuilt(rebuiltBecause("a", "x"))));

        assertEquals(5, reasons.stream().distinct().count());
    }

    @Test
    void aFailureUsesTheDescriptionItWasGiven() {
        assertEquals("compilation failed (javac exit code 1)",
                reasonOf(failed("core", "compilation failed (javac exit code 1)", "")));
    }

    // ---- blocked ----

    @Test
    void aTargetBlockedDirectlyByAFailureNamesTheFailedDependency() {
        Map<String, TargetReport> all = Map.of("core", failed("core", "boom", ""), "model", blocked("model", "core"));

        assertEquals("dependency [core] failed to compile", Explainer.reason(all.get("model"), all));
    }

    @Test
    void aTargetBlockedFurtherDownNamesTheRootCause() {
        Map<String, TargetReport> all = Map.of(
                "core", failed("core", "boom", ""),
                "model", blocked("model", "core"),
                "service", blocked("service", "model"));

        assertEquals("dependency [model] did not build (root cause: [core] failed to compile)",
                Explainer.reason(all.get("service"), all));
    }

    @Test
    void severalFailedBlockersAreAllNamed() {
        Map<String, TargetReport> all = Map.of(
                "a", failed("a", "boom", ""), "b", failed("b", "boom", ""), "join", blocked("join", "a", "b"));

        assertEquals("dependencies [a, b] failed to compile", Explainer.reason(all.get("join"), all));
    }

    @Test
    void aMixOfFailedAndBlockedBlockersReportsEveryRootCauseSorted() {
        Map<String, TargetReport> all = Map.of(
                "z", failed("z", "boom", ""),
                "y", failed("y", "boom", ""),
                "mid", blocked("mid", "z"),
                "join", blocked("join", "mid", "y"));

        assertEquals("dependencies [mid, y] did not build (root cause: [y, z] failed to compile)",
                Explainer.reason(all.get("join"), all));
    }

    @Test
    void aSharedRootCauseReachedByTwoPathsIsNamedOnce() {
        Map<String, TargetReport> all = Map.of(
                "base", failed("base", "boom", ""),
                "left", blocked("left", "base"),
                "right", blocked("right", "base"),
                "top", blocked("top", "left", "right"));

        assertEquals("dependencies [left, right] did not build (root cause: [base] failed to compile)",
                Explainer.reason(all.get("top"), all));
    }

    // ---- the run report ----

    @Test
    void theRunReportListsEveryTargetWithAlignedColumnsAndASummary() {
        List<TargetReport> reports = List.of(
                skipped("core"),
                rebuilt(build("model", Reason.FINGERPRINT_CHANGED)),
                rebuilt(rebuiltBecause("service", "model")));

        assertEquals(List.of(
                "SKIPPED  core     fingerprint unchanged (cache hit)",
                "REBUILT  model    source fingerprint changed (sources or compiler flags)",
                "REBUILT  service  dependency [model] was rebuilt",
                "",
                "Summary: 2 rebuilt, 1 skipped, 0 failed, 0 blocked"), Explainer.runReport(reports));
    }

    @Test
    void aFailedTargetShowsTheCompilersOutputIndentedUnderIt() {
        List<TargetReport> reports = List.of(
                failed("core", "compilation failed (javac exit code 1)",
                        "core/src/A.java:3: error: oops\n    int x = 1;\n\n1 error\n\n"),
                blocked("model", "core"));

        assertEquals(List.of(
                "FAILED   core   compilation failed (javac exit code 1)",
                "    core/src/A.java:3: error: oops",
                "        int x = 1;",
                "",
                "    1 error",
                "BLOCKED  model  dependency [core] failed to compile",
                "",
                "Summary: 0 rebuilt, 0 skipped, 1 failed, 1 blocked"), Explainer.runReport(reports));
    }

    @Test
    void aFailureWithoutCompilerOutputAddsNoIndentedBlock() {
        List<String> lines = Explainer.runReport(List.of(failed("core", "unexpected error: boom", "")));

        assertEquals(List.of("FAILED   core  unexpected error: boom", "", "Summary: 0 rebuilt, 0 skipped, 1 failed, 0 blocked"), lines);
    }

    @Test
    void theSummaryCountsEveryStateAndAlwaysListsAllFour() {
        List<TargetReport> reports = List.of(
                skipped("a"), skipped("b"), rebuilt(build("c", Reason.NO_PREVIOUS_BUILD)),
                failed("d", "boom", ""), blocked("e", "d"), blocked("f", "d"));

        List<String> lines = Explainer.runReport(reports);

        assertEquals("Summary: 1 rebuilt, 2 skipped, 1 failed, 2 blocked", lines.get(lines.size() - 1));
    }

    @Test
    void labelsFollowTheSpecification() {
        assertEquals("REBUILT", Explainer.label(TaskState.SUCCESS));
        assertEquals("SKIPPED", Explainer.label(TaskState.SKIPPED));
        assertEquals("BLOCKED", Explainer.label(TaskState.BLOCKED));
        assertEquals("FAILED", Explainer.label(TaskState.FAILED));
        assertThrows(IllegalArgumentException.class, () -> Explainer.label(TaskState.RUNNING));
    }

    @Test
    void theSameReportsAlwaysGiveTheSameText() {
        List<TargetReport> reports = List.of(
                skipped("core"), failed("model", "boom", "x.java:1: error\n1 error"), blocked("service", "model"));

        assertEquals(Explainer.runReport(reports), Explainer.runReport(new ArrayList<>(reports)));
    }

    @Test
    void theReportFollowsTheInputOrderNotAlphabeticalOrder() {
        List<TargetReport> reports = List.of(skipped("zeta"), skipped("alpha"));

        List<String> lines = Explainer.runReport(reports);

        assertTrue(lines.get(0).contains("zeta") && lines.get(1).contains("alpha"), lines.toString());
    }

    // ---- explaining one target before a build ----

    private static BuildPlan planOfChain(Map<String, CacheLookup> lookups) {
        DependencyGraph graph = new DependencyGraph(Map.of(
                "core", List.of(), "model", List.of("core"), "service", List.of("model"), "cli", List.of("service")));
        Map<String, String> fingerprints = new HashMap<>();
        graph.targets().forEach(target -> fingerprints.put(target, "fp-" + target));
        return IncrementalPlanner.plan(graph, fingerprints, lookups);
    }

    private static Map<String, CacheLookup> allHitsExcept(Object... targetAndLookup) {
        Map<String, CacheLookup> lookups = new HashMap<>();
        List.of("core", "model", "service", "cli").forEach(target -> lookups.put(target, CacheLookup.HIT));
        for (int i = 0; i < targetAndLookup.length; i += 2) {
            lookups.put((String) targetAndLookup[i], (CacheLookup) targetAndLookup[i + 1]);
        }
        return lookups;
    }

    @Test
    void aSkippedTargetIsExplainedInThreeLines() {
        BuildPlan plan = planOfChain(allHitsExcept("model", CacheLookup.FINGERPRINT_MISMATCH));

        assertEquals(List.of(
                "Target:   core",
                "Decision: SKIP",
                "Reason:   fingerprint unchanged (cache hit)"), Explainer.plannedTrace(plan, "core"));
    }

    @Test
    void aTargetRebuiltForItsOwnReasonHasNoTrace() {
        BuildPlan plan = planOfChain(allHitsExcept("model", CacheLookup.FINGERPRINT_MISMATCH));

        assertEquals(List.of(
                "Target:   model",
                "Decision: REBUILD",
                "Reason:   source fingerprint changed (sources or compiler flags)"), Explainer.plannedTrace(plan, "model"));
    }

    @Test
    void aDependentIsTracedBackThroughEveryLinkOfTheChain() {
        BuildPlan plan = planOfChain(allHitsExcept("model", CacheLookup.FINGERPRINT_MISMATCH));

        assertEquals(List.of(
                "Target:   cli",
                "Decision: REBUILD",
                "Reason:   dependency [service] will be rebuilt",
                "Trace:",
                "  cli: dependency [service] will be rebuilt",
                "  service: dependency [model] will be rebuilt",
                "  model: source fingerprint changed (sources or compiler flags)"), Explainer.plannedTrace(plan, "cli"));
    }

    @Test
    void everyOriginOfARebuildIsShownWithItsOwnReason() {
        BuildPlan plan = planOfChain(allHitsExcept("core", CacheLookup.ARTIFACT_MISSING, "service", CacheLookup.NO_ENTRY));

        List<String> trace = Explainer.plannedTrace(plan, "model");

        assertEquals(List.of(
                "Target:   model",
                "Decision: REBUILD",
                "Reason:   dependency [core] will be rebuilt",
                "Trace:",
                "  model: dependency [core] will be rebuilt",
                "  core: cached artifact missing or invalid"), trace);
        assertEquals("Reason:   no previous build", Explainer.plannedTrace(plan, "service").get(2));
    }

    @Test
    void aDiamondsSharedOriginAppearsOnceInTheTrace() {
        DependencyGraph graph = new DependencyGraph(Map.of(
                "base", List.of(), "left", List.of("base"), "right", List.of("base"), "top", List.of("left", "right")));
        Map<String, String> fingerprints = Map.of("base", "1", "left", "2", "right", "3", "top", "4");
        Map<String, CacheLookup> lookups = Map.of("base", CacheLookup.FINGERPRINT_MISMATCH,
                "left", CacheLookup.HIT, "right", CacheLookup.HIT, "top", CacheLookup.HIT);
        BuildPlan plan = IncrementalPlanner.plan(graph, fingerprints, lookups);

        assertEquals(List.of(
                "Target:   top",
                "Decision: REBUILD",
                "Reason:   dependencies [left, right] will be rebuilt",
                "Trace:",
                "  top: dependencies [left, right] will be rebuilt",
                "  left: dependency [base] will be rebuilt",
                "  right: dependency [base] will be rebuilt",
                "  base: source fingerprint changed (sources or compiler flags)"), Explainer.plannedTrace(plan, "top"));
    }

    @Test
    void explainingATargetThePlanDoesNotKnowIsRejected() {
        BuildPlan plan = planOfChain(allHitsExcept());

        assertThrows(IllegalArgumentException.class, () -> Explainer.plannedTrace(plan, "ghost"));
    }

    @Test
    void explanationsDoNotDependOnHowTheInputMapsWereOrdered() {
        Map<String, CacheLookup> one = allHitsExcept("model", CacheLookup.FINGERPRINT_MISMATCH);
        List<String> keys = new ArrayList<>(one.keySet());
        Collections.reverse(keys);
        Map<String, CacheLookup> reversed = new LinkedHashMap<>();
        keys.forEach(key -> reversed.put(key, one.get(key)));

        assertEquals(
                Explainer.plannedTrace(planOfChain(one), "cli"),
                Explainer.plannedTrace(planOfChain(reversed), "cli"));
    }

    // ---- TargetReport consistency ----

    @Test
    void aReportMustAgreeWithItsDecisionAndState() {
        Decision buildDecision = build("a", Reason.NO_PREVIOUS_BUILD);

        assertThrows(IllegalArgumentException.class,
                () -> new TargetReport("a", buildDecision, TaskState.SKIPPED, List.of(), "", ""));
        assertThrows(IllegalArgumentException.class,
                () -> new TargetReport("a", skip("a"), TaskState.SUCCESS, List.of(), "", ""));
        assertThrows(IllegalArgumentException.class,
                () -> new TargetReport("b", buildDecision, TaskState.SUCCESS, List.of(), "", ""));
        assertThrows(IllegalArgumentException.class,
                () -> new TargetReport("a", buildDecision, TaskState.BLOCKED, List.of(), "", ""));
        assertThrows(IllegalArgumentException.class,
                () -> new TargetReport("a", buildDecision, TaskState.FAILED, List.of(), "", ""));
        assertThrows(IllegalArgumentException.class,
                () -> new TargetReport("a", buildDecision, TaskState.SUCCESS, List.of(), "", "stray output"));
        assertThrows(IllegalArgumentException.class,
                () -> new TargetReport("a", buildDecision, TaskState.RUNNING, List.of(), "", ""));
    }
}
