package com.forgegraph.engine;

import com.forgegraph.exec.TaskState;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * What a run did to every target in the plan.
 *
 * @param outcomes one outcome per target, in the plan's build order, so the summary reads the same however the
 *                 worker threads happened to interleave
 */
public record ExecutionSummary(List<TargetOutcome> outcomes) {

    public ExecutionSummary {
        outcomes = List.copyOf(outcomes);
        Set<String> seen = new HashSet<>();
        for (TargetOutcome outcome : outcomes) {
            if (!seen.add(outcome.target())) {
                throw new IllegalArgumentException("Duplicate outcome for target '" + outcome.target() + "'");
            }
        }
    }

    public Optional<TargetOutcome> outcomeFor(String target) {
        return outcomes.stream().filter(outcome -> outcome.target().equals(target)).findFirst();
    }

    public List<String> built() {
        return targetsIn(TaskState.SUCCESS);
    }

    public List<String> failed() {
        return targetsIn(TaskState.FAILED);
    }

    public List<String> blocked() {
        return targetsIn(TaskState.BLOCKED);
    }

    public List<String> skipped() {
        return targetsIn(TaskState.SKIPPED);
    }

    /** True if nothing failed and nothing was blocked. */
    public boolean succeeded() {
        return failed().isEmpty() && blocked().isEmpty();
    }

    private List<String> targetsIn(TaskState state) {
        return outcomes.stream()
                .filter(outcome -> outcome.state() == state)
                .map(TargetOutcome::target)
                .toList();
    }
}
