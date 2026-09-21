package com.forgegraph.engine;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.forgegraph.cache.ArtifactCache;
import com.forgegraph.cache.BuildState;
import com.forgegraph.cache.CacheLookup;
import com.forgegraph.cache.StateStore;
import com.forgegraph.cache.TargetRecord;
import com.forgegraph.compile.CompileRequest;
import com.forgegraph.compile.CompileResult;
import com.forgegraph.engine.BuildResult.Outcome;
import com.forgegraph.graph.DependencyGraph;
import com.forgegraph.graph.GraphException;
import com.forgegraph.plan.Decision;
import com.forgegraph.plan.PlanAction;
import com.forgegraph.plan.Reason;
import com.forgegraph.scan.SourceFile;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.CountDownLatch;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The single-target build flow, with a fake compiler so every outcome can be produced on demand. */
class TargetBuilderTest {

    private static final String STAMP = ".forgegraph-fingerprint";

    @TempDir
    Path root;

    Path cacheDir;
    ArtifactCache cache;
    StateStore store;

    /** cli -> service -> model -> core, and a diamond top -> {left, right} -> base. */
    final DependencyGraph graph = new DependencyGraph(Map.ofEntries(
            Map.entry("core", List.of()),
            Map.entry("model", List.of("core")),
            Map.entry("service", List.of("model")),
            Map.entry("cli", List.of("service")),
            Map.entry("base", List.of()),
            Map.entry("left", List.of("base")),
            Map.entry("right", List.of("base")),
            Map.entry("top", List.of("left", "right"))));

    @BeforeEach
    void setUp() {
        cacheDir = root.resolve(".forgegraph");
        cache = new ArtifactCache(cacheDir);
        store = new StateStore(cacheDir);
    }

    // ---- helpers ----

    private TargetBuilder builder(FakeCompiler compiler) {
        return new TargetBuilder(graph, cache, store, compiler);
    }

    private SourceFile source(String target, String name, String content) throws IOException {
        Path file = root.resolve(target).resolve("src").resolve(name);
        Files.createDirectories(file.getParent());
        Files.writeString(file, content);
        return new SourceFile(target + "/src/" + name, file);
    }

    private BuildTask task(String target, String fingerprint, List<String> flags, String... contents) throws IOException {
        List<SourceFile> sources = new ArrayList<>();
        for (int i = 0; i < contents.length; i++) {
            sources.add(source(target, "S" + i + ".java", contents[i]));
        }
        Decision decision = new Decision(target, PlanAction.BUILD, Reason.NO_PREVIOUS_BUILD, fingerprint, List.of());
        return new BuildTask(decision, sources, flags);
    }

    private BuildTask task(String target, String fingerprint) throws IOException {
        return task(target, fingerprint, List.of(), "class " + target + " {}");
    }

    private BuildResult buildOk(String target, String fingerprint) throws IOException {
        BuildResult result = builder(FakeCompiler.succeeding()).build(task(target, fingerprint));
        assertTrue(result.succeeded(), result.message());
        return result;
    }

    private static Map<String, String> snapshot(Path dir) throws IOException {
        Map<String, String> files = new TreeMap<>();
        try (Stream<Path> walk = Files.walk(dir)) {
            for (Path path : (Iterable<Path>) walk::iterator) {
                if (Files.isRegularFile(path)) {
                    files.put(dir.relativize(path).toString().replace('\\', '/'), Files.readString(path));
                }
            }
        }
        return files;
    }

    // ---- success: compile, promote, record ----

    @Test
    void aSuccessfulBuildPromotesTheArtifactAndRecordsItInTheState() throws IOException {
        BuildResult result = builder(FakeCompiler.succeeding()).build(task("core", "fp1", List.of(), "class Core {}"));

        assertEquals(Outcome.BUILT, result.outcome());
        assertTrue(result.succeeded());
        assertEquals("core", result.target());
        assertEquals(new TargetRecord("core", "fp1", "artifacts/core", TargetRecord.Status.SUCCESS), result.record());
        assertEquals(Map.of("S0.class", "compiled: class Core {}", STAMP, "fp1"), snapshot(cache.artifactDir("core")));

        BuildState state = store.load();
        assertEquals(result.record(), state.get("core").orElseThrow());
        assertEquals(CacheLookup.HIT, cache.lookup(state, "core", "fp1"));
        assertEquals(CacheLookup.FINGERPRINT_MISMATCH, cache.lookup(state, "core", "other"));
    }

    @Test
    void theStagingDirectoryIsGoneAfterASuccessfulBuild() throws IOException {
        buildOk("core", "fp1");

        assertFalse(Files.exists(cacheDir.resolve("staging/core")));
    }

    @Test
    void theCompilerWritesIntoTheStagingDirectoryNotTheArtifactDirectory() throws IOException {
        FakeCompiler compiler = FakeCompiler.succeeding();

        builder(compiler).build(task("core", "fp1"));

        assertEquals(cacheDir.toAbsolutePath().resolve("staging/core"), compiler.lastRequest().outputDir());
        assertNotEquals(cache.artifactDir("core"), compiler.lastRequest().outputDir());
    }

    @Test
    void theCompilerReceivesTheSourcesInSortedOrderAndTheConfiguredFlags() throws IOException {
        List<SourceFile> sources = List.of(
                source("core", "B.java", "class B {}"), source("core", "A.java", "class A {}"));
        Decision decision = new Decision("core", PlanAction.BUILD, Reason.NO_PREVIOUS_BUILD, "fp", List.of());
        FakeCompiler compiler = FakeCompiler.succeeding();

        builder(compiler).build(new BuildTask(decision, sources, List.of("--release", "17", "-g")));

        CompileRequest request = compiler.lastRequest();
        assertEquals(List.of(sources.get(1).absolutePath(), sources.get(0).absolutePath()), request.sources());
        assertEquals(List.of("--release", "17", "-g"), request.compilerFlags());
    }

    @Test
    void theArtifactIsRecordedUnderTheDecisionsFingerprint() throws IOException {
        buildOk("core", "the-fingerprint-from-the-plan");

        assertEquals("the-fingerprint-from-the-plan", store.load().get("core").orElseThrow().fingerprint());
        assertEquals("the-fingerprint-from-the-plan", Files.readString(cache.artifactDir("core").resolve(STAMP)));
    }

    @Test
    void aSuccessfulRebuildReplacesTheArtifactAndTheRecord() throws IOException {
        buildOk("core", "fp1");

        builder(FakeCompiler.succeeding()).build(task("core", "fp2", List.of(), "class Changed {}"));

        assertEquals(Map.of("S0.class", "compiled: class Changed {}", STAMP, "fp2"), snapshot(cache.artifactDir("core")));
        assertEquals("fp2", store.load().get("core").orElseThrow().fingerprint());
        assertEquals(1, store.load().records().size());
    }

    // ---- classpath from the dependency relationships ----

    @Test
    void theClasspathIsEveryTransitiveDependencyArtifactSortedByName() throws IOException {
        buildOk("core", "c");
        buildOk("model", "m");
        buildOk("service", "s");
        FakeCompiler compiler = FakeCompiler.succeeding();

        builder(compiler).build(task("cli", "cl"));

        // cli depends on service directly, on model and core only indirectly: all three are needed.
        assertEquals(
                List.of(cache.artifactDir("core"), cache.artifactDir("model"), cache.artifactDir("service")),
                compiler.lastRequest().classpath());
    }

    @Test
    void aDiamondsSharedDependencyAppearsOnTheClasspathOnce() throws IOException {
        buildOk("base", "b");
        buildOk("left", "l");
        buildOk("right", "r");
        FakeCompiler compiler = FakeCompiler.succeeding();

        builder(compiler).build(task("top", "t"));

        assertEquals(
                List.of(cache.artifactDir("base"), cache.artifactDir("left"), cache.artifactDir("right")),
                compiler.lastRequest().classpath());
    }

    @Test
    void aTargetWithoutDependenciesHasAnEmptyClasspath() throws IOException {
        FakeCompiler compiler = FakeCompiler.succeeding();

        builder(compiler).build(task("core", "c"));

        assertEquals(List.of(), compiler.lastRequest().classpath());
    }

    @Test
    void unrelatedTargetsAreNotOnTheClasspath() throws IOException {
        buildOk("base", "b");
        buildOk("core", "c");
        buildOk("model", "m");
        FakeCompiler compiler = FakeCompiler.succeeding();

        builder(compiler).build(task("service", "s"));

        assertEquals(List.of(cache.artifactDir("core"), cache.artifactDir("model")), compiler.lastRequest().classpath());
    }

    @Test
    void aMissingDependencyArtifactStopsTheBuildBeforeAnythingIsStaged() throws IOException {
        buildOk("core", "c"); // model was never built
        FakeCompiler compiler = FakeCompiler.succeeding();

        BuildResult result = builder(compiler).build(task("service", "s"));

        assertEquals(Outcome.MISSING_DEPENDENCY_ARTIFACT, result.outcome());
        assertFalse(result.succeeded());
        assertTrue(result.message().contains("[model]"), result.message());
        assertNull(result.compilation());
        assertNull(result.record());
        assertEquals(List.of(), compiler.requests(), "the compiler must not even be started");
        assertFalse(Files.exists(cacheDir.resolve("staging/service")));
        assertFalse(Files.exists(cache.artifactDir("service")));
        assertEquals(List.of("core"), List.copyOf(store.load().records().keySet()));
    }

    @Test
    void allMissingDependenciesAreNamed() throws IOException {
        BuildResult result = builder(FakeCompiler.succeeding()).build(task("cli", "c"));

        assertEquals(Outcome.MISSING_DEPENDENCY_ARTIFACT, result.outcome());
        assertTrue(result.message().contains("[core, model, service]"), result.message());
    }

    // ---- compilation failure ----

    @Test
    void aCompilationFailureIsReportedWithTheCompilersOutputAndExitCode() throws IOException {
        FakeCompiler compiler = FakeCompiler.failing(1, "Model.java:3: error: cannot find symbol\n1 error\n");

        BuildResult result = builder(compiler).build(task("core", "fp1"));

        assertEquals(Outcome.COMPILATION_FAILED, result.outcome());
        assertFalse(result.succeeded());
        assertNull(result.record());
        assertEquals("javac exited with code 1", result.message());
        assertEquals(1, result.compilation().exitCode());
        assertTrue(result.compilation().compilerRan());
        assertEquals("Model.java:3: error: cannot find symbol\n1 error\n", result.compilation().output());
    }

    @Test
    void aCompilerThatCouldNotBeRunIsAFailureWithItsReason() throws IOException {
        FakeCompiler compiler = FakeCompiler.failing(CompileResult.NOT_RUN, "Could not run 'javac': no such file");

        BuildResult result = builder(compiler).build(task("core", "fp1"));

        assertEquals(Outcome.COMPILATION_FAILED, result.outcome());
        assertEquals("Could not run 'javac': no such file", result.message());
        assertFalse(result.compilation().compilerRan());
    }

    @Test
    void aFailedFirstBuildLeavesNoArtifactNoStagingAndNoRecord() throws IOException {
        BuildResult result = builder(FakeCompiler.failingAfterPartialOutput("boom")).build(task("core", "fp1"));

        assertEquals(Outcome.COMPILATION_FAILED, result.outcome());
        assertFalse(Files.exists(cache.artifactDir("core")), "partial output must never become an artifact");
        assertFalse(Files.exists(cacheDir.resolve("staging/core")), "staging must be cleaned up");
        assertEquals(BuildState.empty(), store.load());
        assertEquals(CacheLookup.NO_ENTRY, cache.lookup(store.load(), "core", "fp1"));
    }

    @Test
    void aFailedRebuildKeepsThePreviousValidArtifactAndRecord() throws IOException {
        buildOk("core", "fp1");
        Map<String, String> before = snapshot(cache.artifactDir("core"));
        byte[] stateBefore = Files.readAllBytes(cacheDir.resolve("state.json"));

        BuildResult result = builder(FakeCompiler.failingAfterPartialOutput("error")).build(
                task("core", "fp2", List.of(), "class Broken {"));

        assertEquals(Outcome.COMPILATION_FAILED, result.outcome());
        assertEquals(before, snapshot(cache.artifactDir("core")), "the old artifact must be untouched");
        assertFalse(Files.exists(cacheDir.resolve("staging/core")));
        assertArrayEquals(stateBefore, Files.readAllBytes(cacheDir.resolve("state.json")),
                "the state file must not have been rewritten");
        BuildState state = store.load();
        assertEquals(CacheLookup.HIT, cache.lookup(state, "core", "fp1"), "the old build is still valid");
        assertEquals(CacheLookup.FINGERPRINT_MISMATCH, cache.lookup(state, "core", "fp2"),
                "the failed build must not be mistaken for a success");
    }

    @Test
    void aFailureInOneTargetDoesNotAffectAnother() throws IOException {
        buildOk("core", "c");
        Map<String, String> coreBefore = snapshot(cache.artifactDir("core"));

        builder(FakeCompiler.failingAfterPartialOutput("error")).build(task("base", "b"));

        assertEquals(coreBefore, snapshot(cache.artifactDir("core")));
        assertEquals(CacheLookup.HIT, cache.lookup(store.load(), "core", "c"));
        assertEquals(CacheLookup.NO_ENTRY, cache.lookup(store.load(), "base", "b"));
    }

    // ---- staging cleanup ----

    @Test
    void leftoverStagingFromACrashedRunIsClearedBeforeCompiling() throws IOException {
        Path leftover = cache.stage("core").resolve("Stale.class");
        Files.writeString(leftover, "from a crashed build");
        FakeCompiler compiler = FakeCompiler.succeeding();

        builder(compiler).build(task("core", "fp1"));

        assertEquals(List.of(List.of()), compiler.outputDirListingsAtStart(), "the compiler must start with an empty directory");
        assertFalse(Files.exists(cache.artifactDir("core").resolve("Stale.class")), "stale output must not reach the artifact");
    }

    @Test
    void stagingIsRemovedWhenTheCompilerThrows() throws IOException {
        FakeCompiler compiler = FakeCompiler.of(request -> {
            try {
                Files.writeString(request.outputDir().resolve("Partial.class"), "half");
            } catch (IOException e) {
                throw new AssertionError(e);
            }
            throw new IllegalStateException("compiler crashed");
        });

        assertThrows(IllegalStateException.class, () -> builder(compiler).build(task("core", "fp1")));

        assertFalse(Files.exists(cacheDir.resolve("staging/core")));
        assertFalse(Files.exists(cache.artifactDir("core")));
        assertEquals(BuildState.empty(), store.load());
    }

    // ---- storage failures ----

    @Test
    void ifThePromotionFailsTheBuildIsAFailureAndNothingIsRecorded() throws IOException {
        Files.createDirectories(cacheDir);
        Files.writeString(cacheDir.resolve("artifacts"), "a file where the artifacts directory should be");

        BuildResult result = builder(FakeCompiler.succeeding()).build(task("core", "fp1"));

        assertEquals(Outcome.ARTIFACT_STORE_FAILED, result.outcome());
        assertTrue(result.message().startsWith("Compiled, but could not store the result"), result.message());
        assertNotNull(result.compilation());
        assertTrue(result.compilation().succeeded());
        assertNull(result.record());
        assertFalse(Files.exists(cacheDir.resolve("staging/core")), "staging must be cleaned up");
        assertEquals(BuildState.empty(), store.load());
    }

    @Test
    void ifTheStateCannotBeSavedTheBuildIsAFailureAndTheTargetIsNotACacheHit() throws IOException {
        Files.createDirectories(cacheDir.resolve("state.json.tmp")); // a non-empty directory makes StateStore.save fail
        Files.writeString(cacheDir.resolve("state.json.tmp/occupied"), "x");

        BuildResult result = builder(FakeCompiler.succeeding()).build(task("core", "fp1"));

        assertEquals(Outcome.ARTIFACT_STORE_FAILED, result.outcome());
        assertNull(result.record());
        assertEquals(CacheLookup.NO_ENTRY, cache.lookup(store.load(), "core", "fp1"),
                "an unrecorded artifact is never reused");
    }

    @Test
    void aCorruptStateFileIsOverwrittenByTheNextSuccessfulBuild() throws IOException {
        Files.createDirectories(cacheDir);
        Files.writeString(cacheDir.resolve("state.json"), "corrupt {{{");

        BuildResult result = builder(FakeCompiler.succeeding()).build(task("core", "fp1"));

        assertTrue(result.succeeded());
        assertEquals(CacheLookup.HIT, cache.lookup(store.load(), "core", "fp1"));
    }

    // ---- results accumulate across targets ----

    @Test
    void buildingSeveralTargetsAccumulatesRecords() throws IOException {
        buildOk("core", "c");
        buildOk("model", "m");
        buildOk("base", "b");

        BuildState state = store.load();
        assertEquals(List.of("base", "core", "model"), List.copyOf(state.records().keySet()));
        assertEquals(CacheLookup.HIT, cache.lookup(state, "core", "c"));
        assertEquals(CacheLookup.HIT, cache.lookup(state, "model", "m"));
        assertEquals(CacheLookup.HIT, cache.lookup(state, "base", "b"));
    }

    @Test
    void concurrentBuildsOfDifferentTargetsDoNotLoseStateUpdates() throws Exception {
        List<String> targets = new ArrayList<>();
        Map<String, List<String>> edges = new TreeMap<>();
        for (int i = 0; i < 16; i++) {
            targets.add("t" + i);
            edges.put("t" + i, List.of());
        }
        TargetBuilder shared = new TargetBuilder(new DependencyGraph(edges), cache, store, FakeCompiler.succeeding());
        List<BuildTask> tasks = new ArrayList<>();
        for (String target : targets) {
            tasks.add(task(target, "fp-" + target));
        }

        CountDownLatch start = new CountDownLatch(1);
        List<Thread> threads = new ArrayList<>();
        List<BuildResult> results = Collections.synchronizedList(new ArrayList<>());
        for (BuildTask task : tasks) {
            Thread thread = new Thread(() -> {
                try {
                    start.await();
                } catch (InterruptedException e) {
                    return;
                }
                results.add(shared.build(task));
            });
            threads.add(thread);
            thread.start();
        }
        start.countDown();
        for (Thread thread : threads) {
            thread.join();
        }

        assertEquals(16, results.size());
        assertTrue(results.stream().allMatch(BuildResult::succeeded));
        BuildState state = store.load();
        assertEquals(new TreeSet<>(targets), new TreeSet<>(state.records().keySet()),
                "every build's record must be in the state file");
        for (String target : targets) {
            assertEquals(CacheLookup.HIT, cache.lookup(state, target, "fp-" + target));
        }
    }

    // ---- determinism ----

    @Test
    void buildingTheSameTaskInTwoFreshCachesGivesIdenticalArtifactsAndState(@TempDir Path other) throws IOException {
        buildOk("core", "fp1");
        ArtifactCache otherCache = new ArtifactCache(other.resolve(".forgegraph"));
        StateStore otherStore = new StateStore(other.resolve(".forgegraph"));

        new TargetBuilder(graph, otherCache, otherStore, FakeCompiler.succeeding()).build(task("core", "fp1"));

        assertEquals(snapshot(cache.artifactDir("core")), snapshot(otherCache.artifactDir("core")));
        assertArrayEquals(
                Files.readAllBytes(cacheDir.resolve("state.json")),
                Files.readAllBytes(other.resolve(".forgegraph/state.json")));
    }

    // ---- malformed input ----

    @Test
    void aTargetThatIsNotInTheGraphIsRejected() throws IOException {
        BuildTask task = task("ghost", "fp1");

        assertThrows(GraphException.class, () -> builder(FakeCompiler.succeeding()).build(task));
    }

    @Test
    void aSkipDecisionCannotBeBuilt() throws IOException {
        Decision skip = new Decision("core", PlanAction.SKIP, Reason.CACHE_HIT, "fp", List.of());

        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> new BuildTask(skip, List.of(source("core", "A.java", "class A {}")), List.of()));

        assertTrue(e.getMessage().contains("SKIP"), e.getMessage());
    }

    @Test
    void aTaskWithNoSourcesIsRejected() {
        Decision decision = new Decision("core", PlanAction.BUILD, Reason.NO_PREVIOUS_BUILD, "fp", List.of());

        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> new BuildTask(decision, List.of(), List.of()));

        assertTrue(e.getMessage().contains("no source files"), e.getMessage());
    }

    @Test
    void aTaskWithDuplicateSourcesOrBlankFlagsOrNullsIsRejected() throws IOException {
        Decision decision = new Decision("core", PlanAction.BUILD, Reason.NO_PREVIOUS_BUILD, "fp", List.of());
        SourceFile a = source("core", "A.java", "class A {}");

        assertThrows(IllegalArgumentException.class, () -> new BuildTask(decision, List.of(a, a), List.of()));
        assertThrows(IllegalArgumentException.class, () -> new BuildTask(decision, List.of(a), List.of("-g", "")));
        assertThrows(NullPointerException.class, () -> new BuildTask(null, List.of(a), List.of()));
        assertThrows(NullPointerException.class, () -> new BuildTask(decision, null, List.of()));
    }

    @Test
    void aMissingSourceFileOnDiskIsACompilerFailureNotACrash() throws IOException {
        SourceFile ghost = new SourceFile("core/src/Ghost.java", root.resolve("core/src/Ghost.java"));
        Decision decision = new Decision("core", PlanAction.BUILD, Reason.NO_PREVIOUS_BUILD, "fp", List.of());
        FakeCompiler compiler = FakeCompiler.failing(1, "error: file not found: Ghost.java");

        BuildResult result = builder(compiler).build(new BuildTask(decision, List.of(ghost), List.of()));

        assertEquals(Outcome.COMPILATION_FAILED, result.outcome());
        assertFalse(Files.exists(cache.artifactDir("core")));
    }

    // ---- BuildResult invariants ----

    @Test
    void buildResultRejectsInconsistentCombinations() {
        TargetRecord record = new TargetRecord("core", "fp", "artifacts/core", TargetRecord.Status.SUCCESS);
        CompileResult compiled = new CompileResult(0, "", List.of());

        assertThrows(IllegalArgumentException.class, () -> new BuildResult("core", Outcome.BUILT, null, "m", compiled));
        assertThrows(IllegalArgumentException.class,
                () -> new BuildResult("core", Outcome.COMPILATION_FAILED, record, "m", compiled));
        assertThrows(IllegalArgumentException.class,
                () -> new BuildResult("core", Outcome.MISSING_DEPENDENCY_ARTIFACT, null, "m", compiled));
        assertThrows(IllegalArgumentException.class,
                () -> new BuildResult("core", Outcome.COMPILATION_FAILED, null, "m", null));
        assertSame(Outcome.BUILT, new BuildResult("core", Outcome.BUILT, record, "m", compiled).outcome());
    }
}
