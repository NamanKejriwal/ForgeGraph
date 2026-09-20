package com.forgegraph.exec;

import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * What the scheduler did with every task it was given.
 *
 * @param outcomes one outcome per task, sorted by task id, so the report reads the same however the worker
 *                 threads happened to interleave
 */
public record ExecutionReport(List<TaskOutcome> outcomes) {

    public ExecutionReport {
        outcomes = List.copyOf(outcomes);
        Set<String> seen = new HashSet<>();
        for (TaskOutcome outcome : outcomes) {
            if (!seen.add(outcome.taskId())) {
                throw new IllegalArgumentException("Duplicate outcome for task '" + outcome.taskId() + "'");
            }
        }
    }

    public Optional<TaskOutcome> outcomeFor(String taskId) {
        return outcomes.stream().filter(outcome -> outcome.taskId().equals(taskId)).findFirst();
    }

    public List<String> succeeded() {
        return tasksIn(TaskState.SUCCESS);
    }

    public List<String> failed() {
        return tasksIn(TaskState.FAILED);
    }

    public List<String> blocked() {
        return tasksIn(TaskState.BLOCKED);
    }

    /** True if every task ran and succeeded. */
    public boolean allSucceeded() {
        return outcomes.stream().allMatch(TaskOutcome::succeeded);
    }

    private List<String> tasksIn(TaskState state) {
        return outcomes.stream().filter(outcome -> outcome.state() == state).map(TaskOutcome::taskId).toList();
    }
}
