package com.forgegraph.engine;

import com.forgegraph.exec.TaskState;
import com.forgegraph.explain.TargetReport;
import com.forgegraph.plan.BuildPlan;
import com.forgegraph.plan.Decision;
import java.io.File;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * The outcome of one build run.
 *
 * @param plan    what the planner decided
 * @param summary what became of every target
 * @param reports one report per target, in build order, ready to be explained
 */
public record RunResult(BuildPlan plan, ExecutionSummary summary, List<TargetReport> reports) {

    public RunResult {
        reports = List.copyOf(reports);
    }

    /** True if nothing failed and nothing was blocked. */
    public boolean succeeded() {
        return summary.succeeded();
    }

    /**
     * @param projectRoot removed from the front of file names in the compiler's output, so that diagnostics read
     *                    {@code core/src/A.java:3: error} whichever directory the project is in
     */
    static RunResult of(BuildPlan plan, ExecutionSummary summary, Path projectRoot) {
        List<TargetReport> reports = new ArrayList<>();
        for (Decision decision : plan.decisions()) {
            TargetOutcome outcome = summary.outcomeFor(decision.target()).orElseThrow();
            boolean failed = outcome.state() == TaskState.FAILED;
            reports.add(new TargetReport(
                    decision.target(),
                    decision,
                    outcome.state(),
                    outcome.blockedBy(),
                    failed ? failureOf(outcome) : "",
                    failed ? diagnosticsOf(outcome, projectRoot) : ""));
        }
        return new RunResult(plan, summary, reports);
    }

    private static String failureOf(TargetOutcome outcome) {
        BuildResult result = outcome.result();
        if (result == null) { // the build step itself threw, so there is no result
            Throwable error = outcome.error();
            return error == null
                    ? "build failed for an unknown reason"
                    : "unexpected error: " + error.getClass().getSimpleName() + ": " + error.getMessage();
        }
        return switch (result.outcome()) {
            case COMPILATION_FAILED -> result.compilation().compilerRan()
                    ? "compilation failed (javac exit code " + result.compilation().exitCode() + ")"
                    : result.message();
            case ARTIFACT_STORE_FAILED, MISSING_DEPENDENCY_ARTIFACT, INPUTS_CHANGED -> result.message();
            case BUILT -> throw new IllegalStateException("A built target cannot have failed");
        };
    }

    private static String diagnosticsOf(TargetOutcome outcome, Path projectRoot) {
        BuildResult result = outcome.result();
        if (result == null || result.compilation() == null || !result.compilation().compilerRan()) {
            return "";
        }
        return result.compilation().output().replace(projectRoot + File.separator, "");
    }
}
