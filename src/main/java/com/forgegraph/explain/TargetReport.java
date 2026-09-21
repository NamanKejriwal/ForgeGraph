package com.forgegraph.explain;

import com.forgegraph.exec.TaskState;
import com.forgegraph.plan.Decision;
import com.forgegraph.plan.PlanAction;
import java.util.List;
import java.util.Objects;

/**
 * Everything the explanation of one target needs: what the planner decided and what then happened.
 *
 * @param target      the target
 * @param decision    the planner's decision, which carries the reason the target was to be built or skipped
 * @param state       what happened: {@code SUCCESS} (rebuilt), {@code FAILED}, {@code BLOCKED} or {@code SKIPPED}
 * @param blockedBy   the direct dependencies that did not build, sorted; non-empty exactly when BLOCKED
 * @param failure     a one-line description of the failure; non-empty exactly when FAILED
 * @param diagnostics the compiler's own output for a failed target, or empty
 */
public record TargetReport(
        String target, Decision decision, TaskState state, List<String> blockedBy, String failure, String diagnostics) {

    public TargetReport {
        Objects.requireNonNull(target, "target");
        Objects.requireNonNull(decision, "decision");
        Objects.requireNonNull(state, "state");
        Objects.requireNonNull(failure, "failure");
        Objects.requireNonNull(diagnostics, "diagnostics");
        blockedBy = List.copyOf(blockedBy);

        if (!decision.target().equals(target)) {
            throw new IllegalArgumentException("The decision is for '" + decision.target() + "', not '" + target + "'");
        }
        if (!state.isTerminal()) {
            throw new IllegalArgumentException("'" + target + "' has not finished: " + state);
        }
        if ((state == TaskState.SKIPPED) != (decision.action() == PlanAction.SKIP)) {
            throw new IllegalArgumentException("'" + target + "' is " + state + " but the plan said " + decision.action());
        }
        if ((state == TaskState.BLOCKED) == blockedBy.isEmpty()) {
            throw new IllegalArgumentException("'" + target + "' is " + state
                    + (blockedBy.isEmpty() ? " but names no blocker" : " but names blockers " + blockedBy));
        }
        if ((state == TaskState.FAILED) == failure.isBlank()) {
            throw new IllegalArgumentException("'" + target + "' is " + state
                    + (failure.isBlank() ? " but says nothing about the failure" : " but describes a failure"));
        }
        if (state != TaskState.FAILED && !diagnostics.isEmpty()) {
            throw new IllegalArgumentException("'" + target + "' is " + state + " but carries compiler output");
        }
    }
}
