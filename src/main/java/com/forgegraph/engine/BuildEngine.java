package com.forgegraph.engine;

import com.forgegraph.cache.ArtifactCache;
import com.forgegraph.cache.BuildState;
import com.forgegraph.cache.CacheLookup;
import com.forgegraph.cache.StateStore;
import com.forgegraph.cache.TargetRecord;
import com.forgegraph.compile.JavacCompiler;
import com.forgegraph.compile.TargetCompiler;
import com.forgegraph.config.BuildConfig;
import com.forgegraph.config.ConfigException;
import com.forgegraph.config.ConfigLoader;
import com.forgegraph.config.TargetConfig;
import com.forgegraph.exec.Scheduler;
import com.forgegraph.fingerprint.Fingerprinter;
import com.forgegraph.graph.DependencyGraph;
import com.forgegraph.graph.GraphException;
import com.forgegraph.graph.TopologicalSorter;
import com.forgegraph.plan.BuildPlan;
import com.forgegraph.plan.Decision;
import com.forgegraph.plan.IncrementalPlanner;
import com.forgegraph.plan.PlanAction;
import com.forgegraph.scan.ScanException;
import com.forgegraph.scan.SourceFile;
import com.forgegraph.scan.SourceScanner;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * The one place that wires the subsystems into a build, one method per command.
 *
 * <pre>
 * configuration -> graph -> scan -> fingerprint -> cache lookup -> plan -> schedule -> javac -> artifact + state
 * </pre>
 *
 * <p>The engine adds no planning, scheduling, cache or compiler logic of its own: it calls the graph, scanner,
 * fingerprinter, cache, planner and scheduler in that order and passes each one's output to the next. What it does
 * own is the project layout ({@code build.json} in the project root, and everything ForgeGraph writes under
 * {@code .forgegraph/} beside it) and one check made while building: after each compile it asks the fingerprinter
 * again whether the target's sources are still the ones that were planned (see {@link TargetBuilder}).
 *
 * <p>Failures that stop a build before anything runs are thrown: {@link ConfigException} for an invalid
 * {@code build.json}, {@link GraphException} for a cycle or an unknown target, {@link PlanningException} for
 * source directories that cannot be used. Failures while building are not exceptions; they are in the
 * {@link RunResult}.
 */
public final class BuildEngine {

    /** The build configuration, in the project root. */
    public static final String CONFIG_FILE_NAME = "build.json";

    /** Everything ForgeGraph writes: the build state and the artifacts. Nothing outside it is ever touched. */
    public static final String CACHE_DIR_NAME = ".forgegraph";

    private static final String SCAFFOLD = """
            {
              "targets": [
                {
                  "name": "app",
                  "sourceDirs": ["src"],
                  "dependencies": [],
                  "compilerFlags": []
                }
              ]
            }
            """;

    private final Path root;
    private final Path cacheDir;
    private final ArtifactCache cache;
    private final StateStore stateStore;
    private final TargetCompiler compiler;
    private final int maxConcurrency;

    /** An engine that compiles in-process with the JDK's compiler, one worker per processor. */
    public static BuildEngine forProject(Path projectRoot) {
        return new BuildEngine(projectRoot, new JavacCompiler(), Scheduler.defaultConcurrency());
    }

    /**
     * @param projectRoot    the directory holding {@code build.json}; source directories are relative to it
     * @param compiler       what compiles a target; tests substitute a fake
     * @param maxConcurrency how many targets may compile at once
     */
    public BuildEngine(Path projectRoot, TargetCompiler compiler, int maxConcurrency) {
        this.root = projectRoot.toAbsolutePath().normalize();
        this.cacheDir = root.resolve(CACHE_DIR_NAME);
        this.cache = new ArtifactCache(cacheDir);
        this.stateStore = new StateStore(cacheDir);
        this.compiler = compiler;
        this.maxConcurrency = maxConcurrency;
    }

    // ---- init ----

    /**
     * Writes a scaffold {@code build.json} with one target.
     *
     * @throws ConfigException if a {@code build.json} already exists; it is never overwritten
     */
    public Path init() {
        Path file = root.resolve(CONFIG_FILE_NAME);
        try {
            Files.writeString(file, SCAFFOLD, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
        } catch (FileAlreadyExistsException e) {
            throw new ConfigException(CONFIG_FILE_NAME + " already exists; refusing to overwrite it");
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot write " + file, e);
        }
        return file;
    }

    // ---- run ----

    /** Plans the build and carries the plan out. */
    public RunResult run() {
        Prepared prepared = prepare();
        Map<String, BuildTask> tasks = new TreeMap<>();
        for (Decision decision : prepared.plan().decisions()) {
            if (decision.action() == PlanAction.BUILD) {
                String target = decision.target();
                // The very files that were fingerprinted, so the artifact is recorded under what was compiled.
                tasks.put(target, new BuildTask(
                        decision, prepared.sources().get(target), prepared.project().targets().get(target).compilerFlags()));
            }
        }

        TargetBuilder builder = new TargetBuilder(
                prepared.project().graph(), cache, stateStore, compiler, task -> sourcesStillMatch(prepared, task));
        ExecutionSummary summary =
                new PlanExecutor(prepared.project().graph(), builder, maxConcurrency).execute(prepared.plan(), tasks);
        return RunResult.of(prepared.plan(), summary, root);
    }

    /**
     * Whether the task's sources still give the fingerprint the plan was made with. The dependencies' fingerprints
     * are the ones from the plan; only this target's own files are read again. A file that can no longer be read
     * counts as changed.
     */
    private static boolean sourcesStillMatch(Prepared prepared, BuildTask task) {
        Map<String, String> dependencyFingerprints = new HashMap<>();
        for (String dependency : prepared.project().graph().dependenciesOf(task.target())) {
            dependencyFingerprints.put(dependency, prepared.plan().decisionFor(dependency).orElseThrow().fingerprint());
        }
        try {
            return Fingerprinter.fingerprint(task.sources(), task.compilerFlags(), dependencyFingerprints)
                    .equals(task.decision().fingerprint());
        } catch (UncheckedIOException e) {
            return false;
        }
    }

    // ---- explain ----

    /**
     * Plans the build without running it, for a question about one target. Reads the project and the cache and
     * writes nothing.
     *
     * @throws GraphException if {@code target} is not defined
     */
    public BuildPlan planFor(String target) {
        Project project = load();
        requireDefined(project, target);
        return plan(project, scan(project));
    }

    // ---- affected ----

    /**
     * Every target that depends on {@code target}, directly or indirectly, sorted by name. Needs only the
     * configuration: it does not look at the source files.
     *
     * @throws GraphException if {@code target} is not defined
     */
    public List<String> affected(String target) {
        Project project = load();
        requireDefined(project, target);
        return project.graph().transitiveDependentsOf(target);
    }

    // ---- status ----

    /** Summarizes the cache directory and the build state recorded in it. */
    public CacheStatus status() {
        long bytes = 0;
        int files = 0;
        if (Files.exists(cacheDir, LinkOption.NOFOLLOW_LINKS)) {
            for (long size : fileSizesBelow(cacheDir)) {
                bytes += size;
                files++;
            }
        }

        BuildState state = stateStore.load();
        List<CacheStatus.Target> targets = new ArrayList<>();
        for (TargetRecord record : state.records().values()) {
            targets.add(new CacheStatus.Target(
                    record.name(), record.fingerprint(), record.lastStatus().name(), artifactIsValid(state, record)));
        }
        return new CacheStatus(Files.exists(cacheDir, LinkOption.NOFOLLOW_LINKS), bytes, files, targets);
    }

    /** The same check a build makes before reusing an artifact, run against the fingerprint on record. */
    private boolean artifactIsValid(BuildState state, TargetRecord record) {
        try {
            return cache.lookup(state, record.name(), record.fingerprint()) == CacheLookup.HIT;
        } catch (IllegalArgumentException e) {
            return false; // a record with a name that cannot be a target, e.g. from a hand-edited state file
        }
    }

    // ---- clean ----

    /**
     * Deletes the {@code .forgegraph} directory, which holds the build state, every artifact and any staged
     * output. That is everything ForgeGraph owns: nothing else is touched, in particular not {@code build.json}
     * or any source file. Links are never followed, so a link in place of the directory is removed and what it
     * pointed at is left alone.
     */
    public CleanResult clean() {
        if (!Files.exists(cacheDir, LinkOption.NOFOLLOW_LINKS)) {
            return new CleanResult(false, 0);
        }
        int files = fileSizesBelow(cacheDir).size();
        deleteTree(cacheDir);
        return new CleanResult(true, files);
    }

    // ---- the pipeline shared by run and explain ----

    /** The configuration, and the graph built from it. */
    private record Project(Map<String, TargetConfig> targets, DependencyGraph graph, List<String> buildOrder) {
    }

    private record Prepared(Project project, Map<String, List<SourceFile>> sources, BuildPlan plan) {
    }

    private Prepared prepare() {
        Project project = load();
        Map<String, List<SourceFile>> sources = scan(project);
        return new Prepared(project, sources, plan(project, sources));
    }

    /** configuration -> graph. Rejects a cycle, reporting its exact path. */
    private Project load() {
        BuildConfig config = ConfigLoader.load(root.resolve(CONFIG_FILE_NAME));
        Map<String, TargetConfig> targets = new TreeMap<>();
        Map<String, List<String>> dependencies = new TreeMap<>();
        for (TargetConfig target : config.targets()) {
            targets.put(target.name(), target);
            dependencies.put(target.name(), target.dependencies());
        }
        DependencyGraph graph = new DependencyGraph(dependencies);
        return new Project(targets, graph, TopologicalSorter.sort(graph)); // throws GraphException on a cycle
    }

    /** graph -> scan. Every target's problems are reported together, not just the first. */
    private Map<String, List<SourceFile>> scan(Project project) {
        Map<String, List<SourceFile>> sources = new HashMap<>();
        List<String> problems = new ArrayList<>();
        for (String target : project.graph().targets()) { // sorted, so the message never varies
            List<String> sourceDirs = project.targets().get(target).sourceDirs();
            try {
                List<SourceFile> files = SourceScanner.scan(root, sourceDirs);
                if (files.isEmpty()) {
                    problems.add(target + ": no .java files found in " + sourceDirs);
                } else {
                    sources.put(target, files);
                }
            } catch (ScanException e) {
                problems.add(target + ": " + e.getMessage());
            }
        }
        if (!problems.isEmpty()) {
            throw new PlanningException("Cannot plan the build:\n  " + String.join("\n  ", problems));
        }
        return sources;
    }

    /** scan -> fingerprint -> cache lookup -> plan. */
    private BuildPlan plan(Project project, Map<String, List<SourceFile>> sources) {
        DependencyGraph graph = project.graph();

        // A target's fingerprint includes its dependencies' fingerprints, so they are computed in build order.
        Map<String, String> fingerprints = new HashMap<>();
        for (String target : project.buildOrder()) {
            Map<String, String> dependencyFingerprints = new HashMap<>();
            for (String dependency : graph.dependenciesOf(target)) {
                dependencyFingerprints.put(dependency, fingerprints.get(dependency));
            }
            fingerprints.put(target, Fingerprinter.fingerprint(
                    sources.get(target), project.targets().get(target).compilerFlags(), dependencyFingerprints));
        }

        BuildState state = stateStore.load();
        Map<String, CacheLookup> lookups = new HashMap<>();
        for (String target : graph.targets()) {
            lookups.put(target, cache.lookup(state, target, fingerprints.get(target)));
        }
        return IncrementalPlanner.plan(graph, fingerprints, lookups);
    }

    private static void requireDefined(Project project, String target) {
        if (!project.graph().contains(target)) {
            throw new GraphException("Unknown target '" + target + "'. Defined targets: "
                    + String.join(", ", project.graph().targets()));
        }
    }

    // ---- files ----

    /** The size of every regular file below {@code path}, links not followed. */
    private static List<Long> fileSizesBelow(Path path) {
        List<Long> sizes = new ArrayList<>();
        try {
            Files.walkFileTree(path, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attributes) {
                    sizes.add(attributes.size());
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot read " + path, e);
        }
        return sizes;
    }

    /** Deletes {@code path} and everything below it without following links. */
    private static void deleteTree(Path path) {
        try {
            Files.walkFileTree(path, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attributes) throws IOException {
                    Files.delete(file);
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult postVisitDirectory(Path directory, IOException error) throws IOException {
                    if (error != null) {
                        throw error;
                    }
                    Files.delete(directory);
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot delete " + path, e);
        }
    }
}
