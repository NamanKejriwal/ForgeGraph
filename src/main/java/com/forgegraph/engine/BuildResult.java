package com.forgegraph.engine;

import com.forgegraph.cache.TargetRecord;
import com.forgegraph.compile.CompileResult;
import java.util.Objects;

/**
 * The outcome of building one target.
 *
 * @param target      the target that was built
 * @param outcome     what happened
 * @param record      the record now stored in the build state; present exactly when the outcome is {@link Outcome#BUILT}
 * @param message     a one-line summary; for a failure, what went wrong
 * @param compilation what the compiler did, including its full output and exit code; present unless the build
 *                    stopped before the compiler was started
 */
public record BuildResult(String target, Outcome outcome, TargetRecord record, String message, CompileResult compilation) {

    /** Why a build ended the way it did. Only {@link #BUILT} is a success; nothing else is ever recorded. */
    public enum Outcome {

        /** Compiled, stored as the target's artifact, and recorded in the build state. */
        BUILT,

        /** The compiler reported errors, or could not be run ({@code compilation().compilerRan()} tells which). */
        COMPILATION_FAILED,

        /** A dependency's artifact directory does not exist, so the target cannot be compiled against it. */
        MISSING_DEPENDENCY_ARTIFACT,

        /** Compilation succeeded, but the artifact or the build state could not be stored. */
        ARTIFACT_STORE_FAILED,

        /**
         * Compilation succeeded, but the source files no longer match what the target was fingerprinted from, so the
         * result was thrown away. Storing it would record the artifact under a fingerprint of sources it was not
         * built from.
         */
        INPUTS_CHANGED
    }

    public BuildResult {
        Objects.requireNonNull(target, "target");
        Objects.requireNonNull(outcome, "outcome");
        Objects.requireNonNull(message, "message");
        if ((outcome == Outcome.BUILT) != (record != null)) {
            throw new IllegalArgumentException("A record must be present exactly when the outcome is BUILT");
        }
        if (outcome == Outcome.MISSING_DEPENDENCY_ARTIFACT && compilation != null) {
            throw new IllegalArgumentException("The compiler is never started when a dependency artifact is missing");
        }
        if (outcome != Outcome.MISSING_DEPENDENCY_ARTIFACT && compilation == null) {
            throw new IllegalArgumentException("The compilation result is required once the compiler was started");
        }
    }

    public boolean succeeded() {
        return outcome == Outcome.BUILT;
    }
}
