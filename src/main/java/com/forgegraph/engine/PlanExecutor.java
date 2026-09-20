package com.forgegraph.engine;

import com.forgegraph.exec.ExecutionReport;
import com.forgegraph.exec.Scheduler;
import com.forgegraph.exec.TaskOutcome;
import com.forgegraph.exec.TaskState;
import com.forgegraph.graph.DependencyGraph;
import com.forgegraph.plan.BuildPlan;
import com.forgegraph.plan.Decision;
import com.forgegraph.plan.PlanAction;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Runs a {@link BuildPlan}: hands the plan's BUILD targets to the {@link Scheduler} as a task graph, and
 * reports what became of every target.
 *
 * <h2>Which dependencies constrain the schedule</h2>
 * Only the targets being rebuilt are scheduled, and the edges between them are the direct dependencies that are
 * <b>also being rebuilt</b>. A dependency that the plan skipped needs no edge: a skipped target is a verified
 * cache hit, so its artifact already exists and already matches its fingerprint, and a dependent of it can start
 * straight away.
 *
 * <p>The edges are taken from the graph, not from {@link Decision#causes()}. The causes are an explanation,
 * and they are deliberately empty when a target is being rebuilt for a reason of its own even though a
 * dependency is also being rebuilt; using them as edges would drop those orderings.
 *
 * <h2>Why a failure blocks its dependents even when their artifacts look fine</h2>
 * {@link TargetBuilder} can only check that a dependency's artifact directory exists, and after a failed
 * rebuild the previous artifact is still sitting there, valid-looking but stale. Deciding not to run a dependent
 * at all is therefore the scheduler's job, and the scheduler never starts a target until every rebuilt
 * dependency has succeeded in this run.
 */
public final class PlanExecutor {

    private final DependencyGraph graph;
    private final TargetBuilder builder;
    private final Scheduler scheduler;

    /**
     * @param maxConcurrency how many targets may compile at once; 1 gives a sequential build
     */
    public PlanExecutor(DependencyGraph graph, TargetBuilder builder, int maxConcurrency) {
        this.graph = graph;
        this.builder = builder;
        this.scheduler = new Scheduler(maxConcurrency);
    }

    public int maxConcurrency() {
        return scheduler.maxConcurrency();
    }

    /**
     * Builds everything the plan marks BUILD, as concurrently as the dependencies allow.
     *
     * @param plan  the plan to carry out
     * @param tasks the task for every BUILD target in the plan, keyed by target name
     * @return one outcome per target in the plan, in the plan's order
     * @throws IllegalArgumentException if {@code tasks} does not cover exactly the plan's BUILD targets, or a
     *                                  task does not match its decision
     */
    public ExecutionSummary execute(BuildPlan plan, Map<String, BuildTask> tasks) {
        Set<String> toBuild = new TreeSet<>(plan.targetsToBuild());
        requireTaskPerBuildTarget(plan, tasks, toBuild);

        Map<String, List<String>> dependencies = new TreeMap<>();
        for (String target : toBuild) {
            dependencies.put(target, graph.dependenciesOf(target).stream().filter(toBuild::contains).toList());
        }

        // Filled in on worker threads, read once the scheduler has returned.
        Map<String, BuildResult> results = new ConcurrentHashMap<>();
        ExecutionReport report = scheduler.run(dependencies, target -> {
            BuildResult result = builder.build(tasks.get(target));
            results.put(target, result);
            return result.succeeded();
        });

        return summarize(plan, report, results);
    }

    private static ExecutionSummary summarize(
            BuildPlan plan, ExecutionReport report, Map<String, BuildResult> results) {
        List<TargetOutcome> outcomes = new ArrayList<>();
        for (Decision decision : plan.decisions()) {
            String target = decision.target();
            if (decision.action() == PlanAction.SKIP) {
                outcomes.add(new TargetOutcome(target, TaskState.SKIPPED, null, List.of(), null));
                continue;
            }
            TaskOutcome task = report.outcomeFor(target)
                    .orElseThrow(() -> new IllegalStateException("The scheduler did not report on '" + target + "'"));
            // A blocked target never ran, so it never recorded a result; TargetOutcome rejects one anyway.
            outcomes.add(new TargetOutcome(
                    target, task.state(), results.get(target), task.blockedBy(), task.error()));
        }
        return new ExecutionSummary(outcomes);
    }

    private static void requireTaskPerBuildTarget(BuildPlan plan, Map<String, BuildTask> tasks, Set<String> toBuild) {
        Set<String> missing = new TreeSet<>(toBuild);
        missing.removeAll(tasks.keySet());
        Set<String> unexpected = new TreeSet<>(tasks.keySet());
        unexpected.removeAll(toBuild);
        if (!missing.isEmpty() || !unexpected.isEmpty()) {
            throw new IllegalArgumentException("There must be one task per BUILD target"
                    + (missing.isEmpty() ? "" : "; missing: " + missing)
                    + (unexpected.isEmpty() ? "" : "; not in the plan as BUILD: " + unexpected));
        }
        for (String target : toBuild) {
            Decision planned = plan.decisionFor(target).orElseThrow();
            if (!tasks.get(target).decision().equals(planned)) {
                throw new IllegalArgumentException("The task for '" + target + "' carries a different decision");
            }
        }
    }
}
