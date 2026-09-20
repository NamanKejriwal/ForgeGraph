package com.forgegraph.plan;

import java.util.List;
import java.util.Objects;

/**
 * The planner's verdict for one target.
 *
 * @param target      target name
 * @param action      BUILD or SKIP
 * @param reason      why; {@link Reason#CACHE_HIT} if and only if the action is SKIP
 * @param fingerprint the target's current fingerprint, carried along so whoever executes the plan knows what
 *                    a successful build of this target must be recorded under
 * @param causes      the direct dependencies that are being rebuilt, sorted by name; non-empty if and only if
 *                    the reason is {@link Reason#DEPENDENCY_REBUILT}
 */
public record Decision(String target, PlanAction action, Reason reason, String fingerprint, List<String> causes) {

    public Decision {
        requireText(target, "target");
        requireText(fingerprint, "fingerprint");
        Objects.requireNonNull(action, "action");
        Objects.requireNonNull(reason, "reason");
        causes = List.copyOf(causes);

        if ((action == PlanAction.SKIP) != (reason == Reason.CACHE_HIT)) {
            throw new IllegalArgumentException(
                    "Inconsistent decision for '" + target + "': " + action + " cannot have reason " + reason);
        }
        if ((reason == Reason.DEPENDENCY_REBUILT) == causes.isEmpty()) {
            throw new IllegalArgumentException("Inconsistent decision for '" + target + "': reason " + reason
                    + (causes.isEmpty() ? " needs at least one cause" : " must not have causes"));
        }
    }

    private static void requireText(String value, String field) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(field + " must be a non-empty string");
        }
    }
}
