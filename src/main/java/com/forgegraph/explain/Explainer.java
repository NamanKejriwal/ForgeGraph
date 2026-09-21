package com.forgegraph.explain;

import com.forgegraph.exec.TaskState;
import com.forgegraph.plan.BuildPlan;
import com.forgegraph.plan.Decision;
import com.forgegraph.plan.PlanAction;
import com.forgegraph.plan.Reason;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * Turns decisions and outcomes into text. Explanations are worked out from what the planner already decided
 * ({@link Decision#reason()} and {@link Decision#causes()}) and from what the run then did; nothing here decides
 * anything, and nothing is planned again.
 *
 * <p>The output is deterministic: it is ordered by the order of the input (the build order), every list is
 * sorted, and no wording depends on timing, threads or the machine.
 *
 * <p>The labels follow specification section 9.1: {@code REBUILT}, {@code SKIPPED}, {@code BLOCKED} and
 * {@code FAILED}. A target that is being rebuilt because a dependency is says <i>rebuilt</i> rather than
 * <i>changed</i>: that dependency may have been rebuilt only because its artifact was missing, in which case it
 * did not change.
 */
public final class Explainer {

    private static final int LABEL_WIDTH = 7;

    private Explainer() {
    }

    // ---- a finished run ----

    /**
     * The report printed after a build: one line per target with its final state and the reason, the compiler's
     * output under any failed target, and a summary line.
     *
     * @param reports one report per target, in build order
     */
    public static List<String> runReport(List<TargetReport> reports) {
        Map<String, TargetReport> byTarget = new HashMap<>(); // looked up by name only, never iterated
        reports.forEach(report -> byTarget.put(report.target(), report));
        int width = reports.stream().mapToInt(report -> report.target().length()).max().orElse(0);

        List<String> lines = new ArrayList<>();
        Map<TaskState, Integer> counts = new EnumMap<>(TaskState.class);
        for (TargetReport report : reports) {
            counts.merge(report.state(), 1, Integer::sum);
            lines.add(pad(label(report.state()), LABEL_WIDTH) + "  " + pad(report.target(), width) + "  "
                    + reason(report, byTarget));
            lines.addAll(indented(report.diagnostics()));
        }
        lines.add("");
        lines.add("Summary: " + counts.getOrDefault(TaskState.SUCCESS, 0) + " rebuilt, "
                + counts.getOrDefault(TaskState.SKIPPED, 0) + " skipped, "
                + counts.getOrDefault(TaskState.FAILED, 0) + " failed, "
                + counts.getOrDefault(TaskState.BLOCKED, 0) + " blocked");
        return lines;
    }

    /** The label for a final state, as in specification section 9.1. */
    public static String label(TaskState state) {
        return switch (state) {
            case SUCCESS -> "REBUILT";
            case SKIPPED -> "SKIPPED";
            case BLOCKED -> "BLOCKED";
            case FAILED -> "FAILED";
            case PENDING, RUNNING -> throw new IllegalArgumentException(state + " is not a final state");
        };
    }

    /** Why the target ended in its final state, in one line. */
    static String reason(TargetReport report, Map<String, TargetReport> all) {
        return switch (report.state()) {
            case SKIPPED -> "fingerprint unchanged (cache hit)";
            case SUCCESS -> reasonForBuild(report.decision(), false);
            case FAILED -> report.failure();
            case BLOCKED -> blockedReason(report, all);
            case PENDING, RUNNING -> throw new IllegalArgumentException(report.state() + " is not a final state");
        };
    }

    private static String blockedReason(TargetReport report, Map<String, TargetReport> all) {
        List<String> blockers = report.blockedBy();
        boolean allFailed = blockers.stream().allMatch(b -> all.get(b) != null && all.get(b).state() == TaskState.FAILED);
        if (allFailed) {
            return noun(blockers) + " " + names(blockers) + " failed to compile";
        }
        return noun(blockers) + " " + names(blockers) + " did not build (root cause: "
                + names(rootCauses(blockers, all)) + " failed to compile)";
    }

    /** The failed targets at the top of the chains of blocked dependencies, sorted. */
    private static List<String> rootCauses(List<String> blockers, Map<String, TargetReport> all) {
        Set<String> roots = new TreeSet<>();
        Set<String> seen = new HashSet<>();
        Deque<String> queue = new ArrayDeque<>(blockers);
        while (!queue.isEmpty()) {
            String name = queue.poll();
            TargetReport report = all.get(name);
            if (report == null || !seen.add(name)) {
                continue;
            }
            if (report.state() == TaskState.FAILED) {
                roots.add(name);
            } else if (report.state() == TaskState.BLOCKED) {
                queue.addAll(report.blockedBy());
            }
        }
        return List.copyOf(roots);
    }

    // ---- a target that has not been built: the explain command ----

    /**
     * Explains why one target is marked to be rebuilt or skipped, following the chain of dependencies back to the
     * targets that started it.
     *
     * @throws IllegalArgumentException if the plan has no decision for {@code target}
     */
    public static List<String> plannedTrace(BuildPlan plan, String target) {
        Decision decision = plan.decisionFor(target)
                .orElseThrow(() -> new IllegalArgumentException("The plan has no decision for '" + target + "'"));

        List<String> lines = new ArrayList<>();
        lines.add("Target:   " + target);
        lines.add("Decision: " + (decision.action() == PlanAction.BUILD ? "REBUILD" : "SKIP"));
        lines.add("Reason:   " + reasonForBuildOrSkip(decision));

        if (decision.reason() == Reason.DEPENDENCY_REBUILT) {
            lines.add("Trace:");
            for (Decision step : chainFrom(plan, decision)) {
                lines.add("  " + step.target() + ": " + reasonForBuildOrSkip(step));
            }
        }
        return lines;
    }

    /** The decision itself, then every decision it depends on for its reason, each once, nearest first. */
    private static List<Decision> chainFrom(BuildPlan plan, Decision start) {
        List<Decision> chain = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>(List.of(start.target()));
        Deque<Decision> queue = new ArrayDeque<>(List.of(start));
        while (!queue.isEmpty()) {
            Decision current = queue.poll();
            chain.add(current);
            for (String cause : current.causes()) { // sorted by the planner
                if (seen.add(cause)) {
                    queue.add(plan.decisionFor(cause).orElseThrow());
                }
            }
        }
        return chain;
    }

    // ---- wording shared by both ----

    /** The reason for a plan that has not run yet. */
    private static String reasonForBuildOrSkip(Decision decision) {
        return decision.action() == PlanAction.SKIP ? "fingerprint unchanged (cache hit)" : reasonForBuild(decision, true);
    }

    /** @param planned true for a plan that has not run yet ("will be rebuilt"), false after a run ("was rebuilt") */
    private static String reasonForBuild(Decision decision, boolean planned) {
        return switch (decision.reason()) {
            case NO_PREVIOUS_BUILD -> "no previous build";
            case FINGERPRINT_CHANGED -> "source fingerprint changed (sources or compiler flags)";
            case ARTIFACT_MISSING -> "cached artifact missing or invalid";
            case DEPENDENCY_REBUILT -> {
                List<String> causes = decision.causes();
                String verb = planned ? "will be" : causes.size() == 1 ? "was" : "were";
                yield noun(causes) + " " + names(causes) + " " + verb + " rebuilt";
            }
            case CACHE_HIT -> throw new IllegalArgumentException("A BUILD decision cannot be a cache hit");
        };
    }

    private static String noun(List<String> names) {
        return names.size() == 1 ? "dependency" : "dependencies";
    }

    /** {@code [a]} or {@code [a, b]}. */
    private static String names(List<String> names) {
        return "[" + String.join(", ", names) + "]";
    }

    private static String pad(String text, int width) {
        return text + " ".repeat(Math.max(0, width - text.length()));
    }

    /** The compiler's output, one indented line per line of output, without trailing blank lines. */
    private static List<String> indented(String diagnostics) {
        if (diagnostics.isBlank()) {
            return List.of();
        }
        List<String> lines = new ArrayList<>(List.of(diagnostics.stripTrailing().split("\\R", -1)));
        return lines.stream().map(line -> line.isEmpty() ? "" : "    " + line).toList();
    }
}
