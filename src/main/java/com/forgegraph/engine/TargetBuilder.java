package com.forgegraph.engine;

import com.forgegraph.cache.ArtifactCache;
import com.forgegraph.cache.StateStore;
import com.forgegraph.cache.TargetRecord;
import com.forgegraph.compile.CompileRequest;
import com.forgegraph.compile.CompileResult;
import com.forgegraph.compile.TargetCompiler;
import com.forgegraph.graph.DependencyGraph;
import com.forgegraph.scan.SourceFile;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Predicate;

/**
 * Turns one BUILD decision into a stored artifact, safely.
 *
 * <pre>
 * 1. find the classpath: the artifact directory of every direct and indirect dependency
 * 2. stage      empty staging directory for the target
 * 3. compile    into the staging directory
 * 4. verify     the sources are still the ones the fingerprint was computed from
 * 5a. success   promote staging to the artifact, then record it in the build state
 * 5b. failure   discard staging; the previous artifact and record are left exactly as they were
 * </pre>
 *
 * <p><b>Why step 4.</b> The fingerprint is computed when the build is planned, but the sources are read again when the
 * compiler runs, possibly much later. A file saved in between would make the artifact belong to different sources
 * than the fingerprint it is recorded under, and once that edit was undone the fingerprint would match again and the
 * wrong artifact would be reused. So a result is stored only if the inputs still match; otherwise it is thrown away
 * and reported as {@link BuildResult.Outcome#INPUTS_CHANGED}, and the next build starts from the sources as they are.
 *
 * <p>Compiler output only ever goes to the staging directory. It reaches the artifact directory by an atomic
 * rename after a successful compile, so a failed, partial or interrupted compile can never replace or corrupt an
 * artifact that is still valid. The build state is written only after that, and only for successes.
 *
 * <p>This class builds one target when asked. It decides nothing about order: the caller must build a target's
 * dependencies first, and must not build a target whose dependency failed, because that dependency's artifact
 * may be an older build. Doing so is the scheduler's job.
 *
 * <p>Safe to call concurrently for different targets: each has its own staging and artifact directories, and
 * the read-modify-write of the build state file is serialized here.
 */
public final class TargetBuilder {

    private final DependencyGraph graph;
    private final ArtifactCache cache;
    private final StateStore stateStore;
    private final TargetCompiler compiler;
    private final Predicate<BuildTask> inputsUnchanged;

    /** Serializes read-modify-write cycles on the state file, which {@link StateStore} requires of its user. */
    private final Object stateLock = new Object();

    /** A builder that trusts the sources not to change while a target compiles. */
    public TargetBuilder(DependencyGraph graph, ArtifactCache cache, StateStore stateStore, TargetCompiler compiler) {
        this(graph, cache, stateStore, compiler, task -> true);
    }

    /**
     * @param inputsUnchanged asked after a successful compile whether the task's sources still match the fingerprint
     *                        in its decision; if not, the result is discarded
     */
    public TargetBuilder(
            DependencyGraph graph,
            ArtifactCache cache,
            StateStore stateStore,
            TargetCompiler compiler,
            Predicate<BuildTask> inputsUnchanged) {
        this.graph = graph;
        this.cache = cache;
        this.stateStore = stateStore;
        this.compiler = compiler;
        this.inputsUnchanged = inputsUnchanged;
    }

    /**
     * Builds {@code task.target()}. Compile errors, a missing dependency artifact and storage problems are
     * returned as a failed {@link BuildResult}.
     *
     * @throws com.forgegraph.graph.GraphException if the target is not in the graph
     */
    public BuildResult build(BuildTask task) {
        String target = task.target();

        // Dependencies come first: no staging is touched if the classpath cannot be satisfied.
        List<String> dependencies = graph.transitiveDependenciesOf(target);
        List<String> missing = dependencies.stream()
                .filter(dependency -> !Files.isDirectory(cache.artifactDir(dependency)))
                .toList();
        if (!missing.isEmpty()) {
            return new BuildResult(target, BuildResult.Outcome.MISSING_DEPENDENCY_ARTIFACT, null,
                    "No artifact for " + (missing.size() == 1 ? "dependency " : "dependencies ") + missing, null);
        }

        try {
            Path staging = cache.stage(target);
            CompileResult compilation = compiler.compile(new CompileRequest(
                    task.sources().stream().map(SourceFile::absolutePath).toList(),
                    classpathOf(dependencies),
                    staging,
                    task.compilerFlags()));
            if (!compilation.succeeded()) {
                return new BuildResult(target, BuildResult.Outcome.COMPILATION_FAILED, null,
                        compilation.compilerRan()
                                ? "javac exited with code " + compilation.exitCode()
                                : compilation.output(),
                        compilation);
            }
            if (!inputsUnchanged.test(task)) {
                return new BuildResult(target, BuildResult.Outcome.INPUTS_CHANGED, null,
                        "Source files of '" + target + "' changed while it was being compiled, so the result was"
                                + " discarded; run the build again",
                        compilation);
            }
            return store(task, compilation);
        } finally {
            // After a promotion the staging directory is gone and this does nothing. On every other path it
            // removes whatever the compiler left behind, so a failed build never leaves a partial artifact.
            discardQuietly(target);
        }
    }

    /** Promotes the staged output and records it. Only ever reached after the compiler succeeded. */
    private BuildResult store(BuildTask task, CompileResult compilation) {
        String target = task.target();
        try {
            TargetRecord record = cache.promote(target, task.decision().fingerprint());
            synchronized (stateLock) {
                stateStore.save(stateStore.load().with(record));
            }
            return new BuildResult(target, BuildResult.Outcome.BUILT, record,
                    "Compiled " + task.sources().size() + " source file(s)", compilation);
        } catch (UncheckedIOException | IllegalStateException e) {
            return new BuildResult(target, BuildResult.Outcome.ARTIFACT_STORE_FAILED, null,
                    "Compiled, but could not store the result: " + e.getMessage(), compilation);
        }
    }

    /** Dependencies are already sorted by name, so the classpath order is the same on every run. */
    private List<Path> classpathOf(List<String> dependencies) {
        List<Path> classpath = new ArrayList<>();
        for (String dependency : dependencies) {
            classpath.add(cache.artifactDir(dependency));
        }
        return classpath;
    }

    private void discardQuietly(String target) {
        try {
            cache.discard(target);
        } catch (UncheckedIOException e) {
            // Best effort: the next stage() for this target starts by clearing anything left here.
        }
    }
}
