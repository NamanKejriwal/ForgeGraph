package com.forgegraph.exec;

import java.util.List;
import java.util.Objects;

/**
 * What became of one task.
 *
 * @param taskId    the task
 * @param state     its final state: SUCCESS, FAILED or BLOCKED
 * @param blockedBy the dependencies that stopped it from running, sorted by name; non-empty exactly when the
 *                  state is {@link TaskState#BLOCKED}
 * @param error     what the action threw, if it threw; always {@code null} unless the state is
 *                  {@link TaskState#FAILED}, and {@code null} there too when the action simply returned false
 */
public record TaskOutcome(String taskId, TaskState state, List<String> blockedBy, Throwable error) {

    public TaskOutcome {
        Objects.requireNonNull(taskId, "taskId");
        Objects.requireNonNull(state, "state");
        blockedBy = List.copyOf(blockedBy);
        if (!state.isTerminal()) {
            throw new IllegalArgumentException("'" + taskId + "' ended in the non-terminal state " + state);
        }
        if ((state == TaskState.BLOCKED) == blockedBy.isEmpty()) {
            throw new IllegalArgumentException("'" + taskId + "' is " + state
                    + (blockedBy.isEmpty() ? " but names no blocker" : " but names blockers " + blockedBy));
        }
        if (error != null && state != TaskState.FAILED) {
            throw new IllegalArgumentException("'" + taskId + "' is " + state + " but carries an error");
        }
    }

    public boolean succeeded() {
        return state == TaskState.SUCCESS;
    }
}
