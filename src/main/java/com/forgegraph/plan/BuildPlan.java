package com.forgegraph.plan;

import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * The complete, immutable outcome of planning: exactly one {@link Decision} per target.
 *
 * @param decisions one decision per target, in build order: every target comes after all of its dependencies
 */
public record BuildPlan(List<Decision> decisions) {

    public BuildPlan {
        decisions = List.copyOf(decisions);
        Set<String> seen = new HashSet<>();
        for (Decision decision : decisions) {
            if (!seen.add(decision.target())) {
                throw new IllegalArgumentException("Duplicate decision for target '" + decision.target() + "'");
            }
        }
    }

    public Optional<Decision> decisionFor(String target) {
        return decisions.stream().filter(decision -> decision.target().equals(target)).findFirst();
    }

    /** Targets to compile, in build order. */
    public List<String> targetsToBuild() {
        return targetsWith(PlanAction.BUILD);
    }

    /** Targets whose previous build is reused, in build order. */
    public List<String> targetsToSkip() {
        return targetsWith(PlanAction.SKIP);
    }

    private List<String> targetsWith(PlanAction action) {
        return decisions.stream()
                .filter(decision -> decision.action() == action)
                .map(Decision::target)
                .toList();
    }
}
