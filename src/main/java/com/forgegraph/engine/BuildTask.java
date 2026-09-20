package com.forgegraph.engine;

import com.forgegraph.plan.Decision;
import com.forgegraph.plan.PlanAction;
import com.forgegraph.scan.SourceFile;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;

/**
 * One unit of work: everything needed to turn a BUILD {@link Decision} into an artifact. It names the target
 * (identity), lists the source files to compile (inputs) and the compiler flags. The dependencies come from the
 * graph and the output location from the artifact cache, so neither is repeated here.
 *
 * <p>The sources are the very files that were fingerprinted, not a fresh scan, so the artifact is recorded under
 * the fingerprint of exactly what was compiled. They are sorted by relative path so the compiler always sees them
 * in the same order.
 *
 * @param decision      the planner's decision; its action must be BUILD
 * @param sources       the target's source files, not empty, without duplicate relative paths
 * @param compilerFlags the flags configured for the target, in order
 */
public record BuildTask(Decision decision, List<SourceFile> sources, List<String> compilerFlags) {

    public BuildTask {
        Objects.requireNonNull(decision, "decision");
        if (decision.action() != PlanAction.BUILD) {
            throw new IllegalArgumentException(
                    "Only BUILD decisions can be built, but '" + decision.target() + "' is " + decision.action());
        }
        sources = sources.stream().sorted(Comparator.comparing(SourceFile::relativePath)).toList();
        if (sources.isEmpty()) {
            throw new IllegalArgumentException("Target '" + decision.target() + "' has no source files to compile");
        }
        for (int i = 1; i < sources.size(); i++) {
            if (sources.get(i).relativePath().equals(sources.get(i - 1).relativePath())) {
                throw new IllegalArgumentException("Target '" + decision.target()
                        + "' lists source file '" + sources.get(i).relativePath() + "' twice");
            }
        }
        compilerFlags = List.copyOf(compilerFlags);
        for (String flag : compilerFlags) {
            if (flag.isBlank()) {
                throw new IllegalArgumentException("Target '" + decision.target() + "' has a blank compiler flag");
            }
        }
    }

    public String target() {
        return decision.target();
    }
}
