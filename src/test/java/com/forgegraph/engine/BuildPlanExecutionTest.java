package com.forgegraph.engine;

import static com.forgegraph.compile.Javac.majorVersion;
import static com.forgegraph.compile.Javac.write;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.forgegraph.cache.ArtifactCache;
import com.forgegraph.cache.BuildState;
import com.forgegraph.cache.CacheLookup;
import com.forgegraph.cache.StateStore;
import com.forgegraph.compile.JavacCompiler;
import com.forgegraph.engine.BuildResult.Outcome;
import com.forgegraph.fingerprint.Fingerprinter;
import com.forgegraph.graph.DependencyGraph;
import com.forgegraph.graph.TopologicalSorter;
import com.forgegraph.plan.BuildPlan;
import com.forgegraph.plan.Decision;
import com.forgegraph.plan.IncrementalPlanner;
import com.forgegraph.plan.PlanAction;
import com.forgegraph.plan.Reason;
import com.forgegraph.scan.SourceFile;
import com.forgegraph.scan.SourceScanner;
import java.io.IOException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.api.io.TempDir;

/**
 * The whole compile flow with the real javac, driven by real plans: scan, fingerprint, look up the cache, plan,
 * then build each BUILD decision. The small loop that walks the plan lives in this test only; deciding what to
 * run and when is the scheduler's job and is not implemented yet.
 *
 * <p>Project: {@code cli -> service -> model -> core}. {@code Service} calls a method on the {@code Core} object
 * it gets from {@code Model}, so compiling it needs {@code core} on the classpath although it does not depend on
 * {@code core} directly.
 */
@EnabledIf("com.forgegraph.compile.Javac#isAvailable")
class BuildPlanExecutionTest {

    private static final List<String> FLAGS = List.of("--release", "17");

    private static final String CORE = "package core; public class Core { public String name() { return \"core\"; } }";
    private static final String MODEL = "package model; import core.Core; public class Model { public Core core() { return new Core(); } }";
    private static final String SERVICE = "package service; import model.Model; public class Service { public String run() { return new Model().core().name(); } }";
    private static final String CLI = "package cli; import service.Service; public class Main { public static void main(String[] a) { System.out.println(new Service().run()); } }";

    @TempDir
    Path root;

    ArtifactCache cache;
    StateStore store;
    TargetBuilder builder;

    final DependencyGraph graph = new DependencyGraph(Map.of(
            "core", List.of(),
            "model", List.of("core"),
            "service", List.of("model"),
            "cli", List.of("service")));

    @BeforeEach
    void setUp() throws IOException {
        Path cacheDir = root.resolve(".forgegraph");
        cache = new ArtifactCache(cacheDir);
        store = new StateStore(cacheDir);
        builder = new TargetBuilder(graph, cache, store, new JavacCompiler());
        write(root.resolve("core/src/core/Core.java"), CORE);
        write(root.resolve("model/src/model/Model.java"), MODEL);
        write(root.resolve("service/src/service/Service.java"), SERVICE);
        write(root.resolve("cli/src/cli/Main.java"), CLI);
    }

    // ---- what the engine will do, in miniature ----

    private Map<String, List<SourceFile>> scanAll() {
        Map<String, List<SourceFile>> sources = new HashMap<>();
        for (String target : graph.targets()) {
            sources.put(target, SourceScanner.scan(root, List.of(target + "/src")));
        }
        return sources;
    }

    private Map<String, String> fingerprintAll(Map<String, List<SourceFile>> sources) {
        Map<String, String> fingerprints = new HashMap<>();
        for (String target : TopologicalSorter.sort(graph)) {
            Map<String, String> dependencyFingerprints = new HashMap<>();
            for (String dependency : graph.dependenciesOf(target)) {
                dependencyFingerprints.put(dependency, fingerprints.get(dependency));
            }
            fingerprints.put(target, Fingerprinter.fingerprint(sources.get(target), FLAGS, dependencyFingerprints));
        }
        return fingerprints;
    }

    private BuildPlan plan(Map<String, List<SourceFile>> sources) {
        Map<String, String> fingerprints = fingerprintAll(sources);
        BuildState state = store.load();
        Map<String, CacheLookup> lookups = new HashMap<>();
        for (String target : graph.targets()) {
            lookups.put(target, cache.lookup(state, target, fingerprints.get(target)));
        }
        return IncrementalPlanner.plan(graph, fingerprints, lookups);
    }

    /** Builds the plan's BUILD decisions in plan order, skipping targets whose dependency failed or was skipped for that reason. */
    private Map<String, BuildResult> execute(BuildPlan plan, Map<String, List<SourceFile>> sources) {
        Map<String, BuildResult> results = new LinkedHashMap<>();
        Set<String> notBuilt = new HashSet<>();
        for (Decision decision : plan.decisions()) {
            if (decision.action() != PlanAction.BUILD) {
                continue;
            }
            String target = decision.target();
            if (graph.dependenciesOf(target).stream().anyMatch(notBuilt::contains)) {
                notBuilt.add(target);
                continue;
            }
            BuildResult result = builder.build(new BuildTask(decision, sources.get(target), FLAGS));
            results.put(target, result);
            if (!result.succeeded()) {
                notBuilt.add(target);
            }
        }
        return results;
    }

    private Map<String, BuildResult> run() {
        Map<String, List<SourceFile>> sources = scanAll();
        return execute(plan(sources), sources);
    }

    private BuildPlan currentPlan() {
        return plan(scanAll());
    }

    private static Map<String, String> snapshot(Path dir) throws IOException {
        Map<String, String> files = new TreeMap<>();
        try (Stream<Path> walk = Files.walk(dir)) {
            for (Path path : (Iterable<Path>) walk::iterator) {
                if (Files.isRegularFile(path)) {
                    files.put(dir.relativize(path).toString().replace('\\', '/'),
                            Base64.getEncoder().encodeToString(Files.readAllBytes(path)));
                }
            }
        }
        return files;
    }

    private Map<String, Map<String, String>> snapshotAllArtifacts() throws IOException {
        Map<String, Map<String, String>> all = new TreeMap<>();
        for (String target : graph.targets()) {
            if (Files.isDirectory(cache.artifactDir(target))) {
                all.put(target, snapshot(cache.artifactDir(target)));
            }
        }
        return all;
    }

    // ---- first build ----

    @Test
    void theFirstBuildCompilesEveryTargetAndProducesWorkingClasses() throws Exception {
        BuildPlan plan = currentPlan();
        assertEquals(List.of("core", "model", "service", "cli"), plan.targetsToBuild());
        for (Decision decision : plan.decisions()) {
            assertEquals(Reason.NO_PREVIOUS_BUILD, decision.reason());
        }

        Map<String, BuildResult> results = run();

        assertEquals(List.of("core", "model", "service", "cli"), List.copyOf(results.keySet()));
        results.values().forEach(result -> assertTrue(result.succeeded(), result.message()));
        for (String target : graph.targets()) {
            assertFalse(Files.exists(root.resolve(".forgegraph/staging").resolve(target)));
        }

        // The classes really work together: service calls into core through model's API.
        List<URL> urls = new ArrayList<>();
        for (String target : List.of("core", "model", "service")) {
            urls.add(cache.artifactDir(target).toUri().toURL());
        }
        try (URLClassLoader loader = new URLClassLoader(urls.toArray(new URL[0]), ClassLoader.getPlatformClassLoader())) {
            Class<?> service = loader.loadClass("service.Service");
            Object answer = service.getMethod("run").invoke(service.getConstructor().newInstance());
            assertEquals("core", answer);
        }
    }

    @Test
    void configuredFlagsReachTheRealCompiler() throws IOException {
        run();

        assertEquals(61, majorVersion(cache.artifactDir("core").resolve("core/Core.class")), "--release 17 gives class file version 61");
    }

    @Test
    void anUnchangedProjectIsFullyCachedOnTheSecondRun() throws IOException {
        run();
        Map<String, Map<String, String>> artifacts = snapshotAllArtifacts();

        BuildPlan second = currentPlan();

        assertEquals(List.of(), second.targetsToBuild());
        assertEquals(List.of("core", "model", "service", "cli"), second.targetsToSkip());
        assertEquals(Map.of(), execute(second, scanAll()), "nothing may be built");
        assertEquals(artifacts, snapshotAllArtifacts(), "artifacts must be untouched");
    }

    // ---- incremental rebuild ----

    @Test
    void changingModelRebuildsModelAndItsDependentsButNotCore() throws IOException {
        run();
        Map<String, String> coreBefore = snapshot(cache.artifactDir("core"));
        write(root.resolve("model/src/model/Model.java"), MODEL.replace("public Core core()", "public String tag() { return \"v2\"; } public Core core()"));

        BuildPlan plan = currentPlan();

        assertEquals(PlanAction.SKIP, plan.decisionFor("core").orElseThrow().action());
        Decision model = plan.decisionFor("model").orElseThrow();
        assertEquals(Reason.FINGERPRINT_CHANGED, model.reason());
        Decision service = plan.decisionFor("service").orElseThrow();
        assertEquals(Reason.DEPENDENCY_REBUILT, service.reason(), "its own fingerprint changed too, but the cause is upstream");
        assertEquals(List.of("model"), service.causes());
        assertEquals(List.of("service"), plan.decisionFor("cli").orElseThrow().causes());

        Map<String, BuildResult> results = execute(plan, scanAll());

        assertEquals(List.of("model", "service", "cli"), List.copyOf(results.keySet()));
        results.values().forEach(result -> assertTrue(result.succeeded(), result.message()));
        assertEquals(coreBefore, snapshot(cache.artifactDir("core")), "core must not be rebuilt");
        assertEquals(List.of(), currentPlan().targetsToBuild(), "and now everything is cached again");
    }

    @Test
    void aDeletedArtifactIsRebuiltIdenticallyAndOnlyWhereNeeded() throws IOException {
        run();
        Map<String, Map<String, String>> before = snapshotAllArtifacts();
        try (Stream<Path> walk = Files.walk(cache.artifactDir("service"))) {
            for (Path path : (Iterable<Path>) walk.sorted(Comparator.reverseOrder())::iterator) {
                Files.delete(path);
            }
        }

        BuildPlan plan = currentPlan();

        assertEquals(List.of("core", "model"), plan.targetsToSkip());
        assertEquals(Reason.ARTIFACT_MISSING, plan.decisionFor("service").orElseThrow().reason());
        assertEquals(Reason.DEPENDENCY_REBUILT, plan.decisionFor("cli").orElseThrow().reason());

        Map<String, BuildResult> results = execute(plan, scanAll());

        assertEquals(List.of("service", "cli"), List.copyOf(results.keySet()));
        assertEquals(before, snapshotAllArtifacts(), "javac is deterministic, so the rebuilt artifacts are byte-identical");
    }

    // ---- failure ----

    @Test
    void aCompileErrorKeepsTheOldArtifactsAndBlocksTheDependents() throws IOException {
        run();
        Map<String, Map<String, String>> before = snapshotAllArtifacts();
        byte[] stateBefore = Files.readAllBytes(root.resolve(".forgegraph/state.json"));
        write(root.resolve("model/src/model/Model.java"), "package model; public class Model { this is not java }");

        Map<String, List<SourceFile>> sources = scanAll();
        BuildPlan plan = plan(sources);
        Map<String, BuildResult> results = execute(plan, sources);

        // Only model was attempted; service and cli are never built against a stale model.
        assertEquals(List.of("model"), List.copyOf(results.keySet()));
        BuildResult failure = results.get("model");
        assertEquals(Outcome.COMPILATION_FAILED, failure.outcome());
        assertTrue(failure.compilation().output().contains("Model.java"), failure.compilation().output());
        assertTrue(failure.compilation().output().contains("error:"), failure.compilation().output());

        assertEquals(before, snapshotAllArtifacts(), "every previous artifact, including model's, is preserved");
        assertEquals(List.of(), listStaging(), "no partial output is left behind");
        assertEquals(new String(stateBefore), Files.readString(root.resolve(".forgegraph/state.json")),
                "the failed build must not touch the recorded state");

        // The old model artifact is preserved, but it must not be mistaken for a build of the broken source.
        assertEquals(Reason.FINGERPRINT_CHANGED, currentPlan().decisionFor("model").orElseThrow().reason());

        // Fix the source: everything affected builds cleanly.
        write(root.resolve("model/src/model/Model.java"), MODEL);
        Map<String, BuildResult> repaired = run();
        assertEquals(List.of(), List.copyOf(repaired.keySet()), "back to the recorded sources: still a cache hit");
        assertEquals(before, snapshotAllArtifacts());
    }

    @Test
    void aFailedFirstBuildLeavesNoArtifactAndNoRecord() throws IOException {
        write(root.resolve("core/src/core/Core.java"), "package core; public class Core { broken");

        Map<String, BuildResult> results = run();

        assertEquals(List.of("core"), List.copyOf(results.keySet()), "model, service and cli are blocked");
        assertEquals(Outcome.COMPILATION_FAILED, results.get("core").outcome());
        assertEquals(Map.of(), snapshotAllArtifacts(), "no artifact directory may exist");
        assertEquals(List.of(), listStaging());
        assertEquals(BuildState.empty(), store.load());
        assertEquals(CacheLookup.NO_ENTRY, cache.lookup(store.load(), "core", fingerprintAll(scanAll()).get("core")));
    }

    // ---- corruption ----

    @Test
    void aCorruptedStateFileMeansAFullRebuildThatRepairsIt() throws IOException {
        run();
        Map<String, Map<String, String>> before = snapshotAllArtifacts();
        Files.writeString(root.resolve(".forgegraph/state.json"), "corrupt {{{");

        BuildPlan plan = currentPlan();
        assertEquals(List.of("core", "model", "service", "cli"), plan.targetsToBuild());

        Map<String, BuildResult> results = run();

        assertEquals(4, results.size());
        assertEquals(before, snapshotAllArtifacts());
        assertEquals(List.of(), currentPlan().targetsToBuild(), "the state file has been repaired");
    }

    private List<String> listStaging() throws IOException {
        Path staging = root.resolve(".forgegraph/staging");
        if (!Files.isDirectory(staging)) {
            return List.of();
        }
        try (Stream<Path> entries = Files.list(staging)) {
            return entries.map(p -> p.getFileName().toString()).sorted().toList();
        }
    }
}
