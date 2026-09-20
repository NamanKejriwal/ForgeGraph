package com.forgegraph.engine;

import com.forgegraph.exec.TaskState;
import java.util.List;
import java.util.Objects;

/**
 * What happened to one target over a whole run, whether or not it was executed.
 *
 * @param target    the target
 * @param state     {@link TaskState#SUCCESS} when it was built, {@link TaskState#FAILED} when its build failed,
 *                  {@link TaskState#BLOCKED} when an upstream failure stopped it running, and
 *                  {@link TaskState#SKIPPED} when the plan reused the cache
 * @param result    the build's own result; present when the target was executed, absent when it was skipped or
 *                  blocked, and absent for a failure caused by the builder throwing
 * @param blockedBy the rebuilt dependencies that did not succeed, sorted by name; non-empty exactly when the
 *                  state is {@link TaskState#BLOCKED}
 * @param error     what the builder threw, if it threw
 */
public record TargetOutcome(
        String target, TaskState state, BuildResult result, List<String> blockedBy, Throwable error) {

    public TargetOutcome {
        Objects.requireNonNull(target, "target");
        Objects.requireNonNull(state, "state");
        blockedBy = List.copyOf(blockedBy);
        if ((state == TaskState.BLOCKED) == blockedBy.isEmpty()) {
            throw new IllegalArgumentException("'" + target + "' is " + state
                    + (blockedBy.isEmpty() ? " but names no blocker" : " but names blockers " + blockedBy));
        }
        if (state == TaskState.SUCCESS && (result == null || !result.succeeded())) {
            throw new IllegalArgumentException("'" + target + "' succeeded but carries no successful build result");
        }
        if ((state == TaskState.SKIPPED || state == TaskState.BLOCKED) && result != null) {
            throw new IllegalArgumentException("'" + target + "' is " + state + " but was built");
        }
    }

    public boolean succeeded() {
        return state == TaskState.SUCCESS;
    }
}
