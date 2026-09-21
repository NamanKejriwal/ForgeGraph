package com.forgegraph.engine;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeFalse;

import com.forgegraph.cache.ArtifactCache;
import com.forgegraph.cache.BuildState;
import com.forgegraph.cache.StateStore;
import com.forgegraph.compile.CompileResult;
import com.forgegraph.compile.TargetCompiler;
import com.forgegraph.config.BuildConfig;
import com.forgegraph.config.ConfigException;
import com.forgegraph.config.ConfigLoader;
import com.forgegraph.exec.TaskState;
import com.forgegraph.explain.TargetReport;
import com.forgegraph.graph.GraphException;
import com.forgegraph.plan.BuildPlan;
import com.forgegraph.plan.Decision;
import com.forgegraph.plan.PlanAction;
import com.forgegraph.plan.Reason;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * Every flow the engine offers, end to end but with a fake compiler, so each outcome can be produced on demand
 * and every test is fast and exact. The same flows with the real javac are in the CLI end-to-end tests.
 */
@Timeout(value = 60, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class BuildEngineTest {

    @TempDir
    Path root;

    // ---- helpers ----

    private BuildEngine engine(TargetCompiler compiler) {
        return new BuildEngine(root, compiler, 4);
    }

    private RunResult run() {
        return engine(FakeCompiler.succeeding()).run();
    }

    private static Decision decision(RunResult result, String target) {
        return result.plan().decisionFor(target).orElseThrow();
    }

    private static TargetReport report(RunResult result, String target) {
        return result.reports().stream().filter(r -> r.target().equals(target)).findFirst().orElseThrow();
    }

    private static List<String> targetsIn(RunResult result, TaskState state) {
        return result.reports().stream().filter(r -> r.state() == state).map(TargetReport::target).toList();
    }

    private static void deleteTree(Path dir) throws IOException {
        try (Stream<Path> walk = Files.walk(dir)) {
            for (Path path : (Iterable<Path>) walk.sorted(Comparator.reverseOrder())::iterator) {
                Files.delete(path);
            }
        }
    }

    // ---- build from scratch ----

    @Test
    void aBuildFromScratchRebuildsEveryTargetAndSaysThereWasNoPreviousBuild() {
        TestProject.chain(root);

        RunResult result = run();

        assertTrue(result.succeeded());
        assertEquals(List.of("core", "model", "service", "cli"), targetsIn(result, TaskState.SUCCESS));
        for (Decision decision : result.plan().decisions()) {
            assertEquals(Reason.NO_PREVIOUS_BUILD, decision.reason(), decision.target());
        }
        assertTrue(Files.isDirectory(root.resolve(".forgegraph/artifacts/core")));
        assertEquals(4, new StateStore(root.resolve(".forgegraph")).load().records().size());
    }

    @Test
    void anUnchangedSecondBuildSkipsEverythingAndCompilesNothing() {
        TestProject.chain(root);
        run();
        FakeCompiler second = FakeCompiler.succeeding();

        RunResult result = engine(second).run();

        assertTrue(result.succeeded());
        assertEquals(List.of("core", "model", "service", "cli"), targetsIn(result, TaskState.SKIPPED));
        assertEquals(List.of(), second.requests(), "nothing may be compiled");
    }

    // ---- source changes and propagation ----

    @Test
    void changingASourceRebuildsThatTargetAndEverythingThatDependsOnIt() {
        TestProject project = TestProject.chain(root);
        run();
        project.edit("model", "class model { int changed; }");
        FakeCompiler compiler = FakeCompiler.succeeding();

        RunResult result = engine(compiler).run();

        assertEquals(List.of("core"), targetsIn(result, TaskState.SKIPPED));
        assertEquals(List.of("model", "service", "cli"), targetsIn(result, TaskState.SUCCESS));
        assertEquals(Reason.FINGERPRINT_CHANGED, decision(result, "model").reason());
        assertEquals(Reason.DEPENDENCY_REBUILT, decision(result, "service").reason());
        assertEquals(List.of("model"), decision(result, "service").causes());
        assertEquals(Reason.DEPENDENCY_REBUILT, decision(result, "cli").reason());
        assertEquals(List.of("service"), decision(result, "cli").causes());
        assertEquals(3, compiler.requests().size());
    }

    @Test
    void changingTheLastTargetRebuildsOnlyThatTarget() {
        TestProject project = TestProject.chain(root);
        run();
        project.edit("cli", "class cli { int x; }");

        RunResult result = run();

        assertEquals(List.of("cli"), targetsIn(result, TaskState.SUCCESS));
        assertEquals(List.of("core", "model", "service"), targetsIn(result, TaskState.SKIPPED));
    }

    @Test
    void changingTheFirstTargetRebuildsTheWholeChain() {
        TestProject project = TestProject.chain(root);
        run();
        project.edit("core", "class core { int x; }");

        RunResult result = run();

        assertEquals(List.of("core", "model", "service", "cli"), targetsIn(result, TaskState.SUCCESS));
    }

    @Test
    void aBuildAfterTheChangeIsFullyCachedAgain() {
        TestProject project = TestProject.chain(root);
        run();
        project.edit("model", "class model { int changed; }");
        run();

        assertEquals(List.of("core", "model", "service", "cli"), targetsIn(run(), TaskState.SKIPPED));
    }

    @Test
    void compilerFlagsAreAPartOfTheFingerprintAndArePassedToTheCompiler() {
        TestProject project = TestProject.chain(root);
        project.config("""
                {"targets": [{"name": "core", "sourceDirs": ["core/src"], "compilerFlags": ["-g"]}]}""");
        FakeCompiler first = FakeCompiler.succeeding();
        engine(first).run();
        assertEquals(List.of("-g"), first.lastRequest().compilerFlags());

        project.config("""
                {"targets": [{"name": "core", "sourceDirs": ["core/src"], "compilerFlags": ["-g", "-Xlint:all"]}]}""");
        RunResult changed = run();

        assertEquals(Reason.FINGERPRINT_CHANGED, decision(changed, "core").reason());
    }

    // ---- diamond and disconnected ----

    @Test
    void changingTheBaseOfADiamondRebuildsBothBranchesAndTheJoin() {
        TestProject project = TestProject.diamond(root);
        run();
        project.edit("base", "class base { int x; }");

        RunResult result = run();

        assertEquals(List.of("base", "left", "right", "top"), targetsIn(result, TaskState.SUCCESS));
        assertEquals(List.of("left", "right"), decision(result, "top").causes());
    }

    @Test
    void changingOneBranchOfADiamondLeavesTheOtherAndTheBaseCached() {
        TestProject project = TestProject.diamond(root);
        run();
        project.edit("left", "class left { int x; }");

        RunResult result = run();

        assertEquals(List.of("left", "top"), targetsIn(result, TaskState.SUCCESS));
        assertEquals(List.of("base", "right"), targetsIn(result, TaskState.SKIPPED));
        assertEquals(List.of("left"), decision(result, "top").causes());
    }

    @Test
    void disconnectedTargetsAreRebuiltIndependently() {
        TestProject project = TestProject.disconnected(root);
        run();
        project.edit("b", "class b { int x; }");

        RunResult result = run();

        assertEquals(List.of("b"), targetsIn(result, TaskState.SUCCESS));
        assertEquals(List.of("a", "c"), targetsIn(result, TaskState.SKIPPED));
    }

    // ---- missing or corrupt cache ----

    @Test
    void aMissingArtifactIsRebuiltAlongWithItsDependents() throws IOException {
        TestProject.chain(root);
        run();
        deleteTree(root.resolve(".forgegraph/artifacts/service"));

        RunResult result = run();

        assertEquals(List.of("core", "model"), targetsIn(result, TaskState.SKIPPED));
        assertEquals(Reason.ARTIFACT_MISSING, decision(result, "service").reason());
        assertEquals(Reason.DEPENDENCY_REBUILT, decision(result, "cli").reason());
        assertTrue(Files.isDirectory(root.resolve(".forgegraph/artifacts/service")), "and it is back");
    }

    @Test
    void anArtifactWhoseStampWasTamperedWithIsNotReused() throws IOException {
        TestProject.chain(root);
        run();
        Files.writeString(root.resolve(".forgegraph/artifacts/core/.forgegraph-fingerprint"), "tampered");

        RunResult result = run();

        assertEquals(Reason.ARTIFACT_MISSING, decision(result, "core").reason());
    }

    @Test
    void aCorruptStateFileMeansAFullRebuildThatRepairsTheState() throws IOException {
        TestProject.chain(root);
        run();
        Files.writeString(root.resolve(".forgegraph/state.json"), "corrupt {{{");

        RunResult rebuilt = run();

        assertEquals(List.of("core", "model", "service", "cli"), targetsIn(rebuilt, TaskState.SUCCESS));
        assertEquals(List.of("core", "model", "service", "cli"), targetsIn(run(), TaskState.SKIPPED));
    }

    // ---- compilation failure, blocking and recovery ----

    @Test
    void aCompilationFailureFailsTheTargetAndBlocksEverythingDownstream() {
        TestProject.chain(root);

        RunResult result = engine(FakeCompiler.failingFor("model")).run();

        assertFalse(result.succeeded());
        assertEquals(List.of("core"), targetsIn(result, TaskState.SUCCESS));
        assertEquals(List.of("model"), targetsIn(result, TaskState.FAILED));
        assertEquals(List.of("service", "cli"), targetsIn(result, TaskState.BLOCKED));
        assertEquals(List.of("model"), report(result, "service").blockedBy());
        assertEquals("compilation failed (javac exit code 1)", report(result, "model").failure());
        assertTrue(report(result, "model").diagnostics().contains("simulated failure"));
    }

    @Test
    void aFailedDependencyBlocksItsDependentsEvenThoughTheirOldArtifactsExist() {
        TestProject project = TestProject.chain(root);
        run();
        Map<String, byte[]> before = snapshotOfArtifacts();
        project.edit("core", "class core { broken }");
        FakeCompiler compiler = FakeCompiler.failingFor("core");

        RunResult result = engine(compiler).run();

        assertEquals(List.of("core"), targetsIn(result, TaskState.FAILED));
        assertEquals(List.of("model", "service", "cli"), targetsIn(result, TaskState.BLOCKED));
        assertEquals(1, compiler.requests().size(), "no dependent may even be attempted");
        Map<String, byte[]> after = snapshotOfArtifacts();
        before.forEach((file, bytes) -> assertArrayEquals(bytes, after.get(file), file + " must be untouched"));
    }

    @Test
    void independentBranchesStillFinishWhenOneBranchFails() {
        TestProject.diamond(root);

        RunResult result = engine(FakeCompiler.failingFor("left")).run();

        assertEquals(List.of("base", "right"), targetsIn(result, TaskState.SUCCESS));
        assertEquals(List.of("left"), targetsIn(result, TaskState.FAILED));
        assertEquals(List.of("top"), targetsIn(result, TaskState.BLOCKED));
    }

    @Test
    void afterFixingAFailedBuildTheNextRunRecoversEverything() {
        TestProject.chain(root);
        RunResult broken = engine(FakeCompiler.failingFor("core")).run();
        assertEquals(List.of("core"), targetsIn(broken, TaskState.FAILED));

        RunResult recovered = run();

        assertTrue(recovered.succeeded());
        assertEquals(List.of("core", "model", "service", "cli"), targetsIn(recovered, TaskState.SUCCESS));
        assertEquals(List.of("core", "model", "service", "cli"), targetsIn(run(), TaskState.SKIPPED));
    }

    @Test
    void afterFixingAFailureInTheMiddleOnlyTheAffectedTargetsRebuild() {
        TestProject project = TestProject.chain(root);
        run();
        project.edit("model", "class model { broken }");
        engine(FakeCompiler.failingFor("model")).run();
        project.edit("model", "class model { int fixed; }");

        RunResult recovered = run();

        assertTrue(recovered.succeeded());
        assertEquals(List.of("core"), targetsIn(recovered, TaskState.SKIPPED));
        assertEquals(List.of("model", "service", "cli"), targetsIn(recovered, TaskState.SUCCESS));
    }

    @Test
    void aFailedTargetIsNeverRecordedAsBuilt() {
        TestProject.chain(root);
        engine(FakeCompiler.failingFor("model")).run();

        BuildState state = new StateStore(root.resolve(".forgegraph")).load();

        assertEquals(List.of("core"), List.copyOf(state.records().keySet()));
        assertFalse(Files.exists(root.resolve(".forgegraph/artifacts/model")));
        assertFalse(Files.exists(root.resolve(".forgegraph/staging/model")));
    }

    @Test
    void theCompilersDiagnosticsShowPathsRelativeToTheProject() {
        TestProject.chain(root);
        TargetCompiler compiler = request -> new CompileResult(
                1, request.sources().get(0) + ":1: error: oops\n1 error\n", List.of("fake-javac"));

        RunResult result = engine(compiler).run();

        assertEquals("core/src/S.java:1: error: oops\n1 error\n", report(result, "core").diagnostics());
    }

    @Test
    void aBuildStepThatThrowsIsAFailureNotACrash() {
        TestProject.chain(root);
        TargetCompiler exploding = request -> {
            throw new IllegalStateException("disk on fire");
        };

        RunResult result = engine(exploding).run();

        assertEquals(List.of("core"), targetsIn(result, TaskState.FAILED));
        assertTrue(report(result, "core").failure().contains("disk on fire"), report(result, "core").failure());
        assertEquals(List.of("model", "service", "cli"), targetsIn(result, TaskState.BLOCKED));
    }

    private Map<String, byte[]> snapshotOfArtifacts() {
        Map<String, byte[]> files = new TreeMap<>();
        Path artifacts = root.resolve(".forgegraph/artifacts");
        try (Stream<Path> walk = Files.walk(artifacts)) {
            for (Path path : (Iterable<Path>) walk::iterator) {
                if (Files.isRegularFile(path)) {
                    files.put(artifacts.relativize(path).toString(), Files.readAllBytes(path));
                }
            }
        } catch (IOException e) {
            throw new AssertionError(e);
        }
        return files;
    }

    // ---- invalid projects: nothing runs ----

    @Test
    void aMissingBuildJsonIsAConfigurationError() {
        ConfigException e = assertThrows(ConfigException.class, () -> run());

        assertTrue(e.getMessage().contains("not found"), e.getMessage());
    }

    @Test
    void invalidJsonAbortsBeforeAnythingIsWritten() {
        new TestProject(root).config("{ this is not json");
        FakeCompiler compiler = FakeCompiler.succeeding();

        assertThrows(ConfigException.class, () -> engine(compiler).run());

        assertEquals(List.of(), compiler.requests());
        assertFalse(Files.exists(root.resolve(".forgegraph")), "a failed plan must leave no trace");
    }

    @Test
    void aDependencyOnAnUnknownTargetIsRejected() {
        new TestProject(root).config("""
                {"targets": [{"name": "a", "sourceDirs": ["a/src"], "dependencies": ["ghost"]}]}""");

        ConfigException e = assertThrows(ConfigException.class, () -> run());

        assertTrue(e.getMessage().contains("Unknown target 'ghost'"), e.getMessage());
    }

    @Test
    void aCycleIsRejectedWithItsExactPath() {
        new TestProject(root).targets("a", "c", "b", "a", "c", "b");
        FakeCompiler compiler = FakeCompiler.succeeding();

        GraphException e = assertThrows(GraphException.class, () -> engine(compiler).run());

        assertEquals(List.of("a", "c", "b", "a"), e.cyclePath());
        assertTrue(e.getMessage().contains("a -> c -> b -> a"), e.getMessage());
        assertEquals(List.of(), compiler.requests());
        assertFalse(Files.exists(root.resolve(".forgegraph")));
    }

    @Test
    void aSelfDependencyIsACycle() {
        new TestProject(root).targets("a", "a");

        GraphException e = assertThrows(GraphException.class, () -> run());

        assertEquals(List.of("a", "a"), e.cyclePath());
    }

    @Test
    void everyMissingSourceDirectoryIsReportedWithItsTargetAndNothingRuns() {
        new TestProject(root).config("""
                {"targets": [
                  {"name": "zeta", "sourceDirs": ["zeta/src"]},
                  {"name": "alpha", "sourceDirs": ["alpha/src", "alpha/gen"]}]}""");
        FakeCompiler compiler = FakeCompiler.succeeding();

        PlanningException e = assertThrows(PlanningException.class, () -> engine(compiler).run());

        assertEquals("""
                Cannot plan the build:
                  alpha: Invalid source directories: alpha/src (does not exist); alpha/gen (does not exist)
                  zeta: Invalid source directories: zeta/src (does not exist)""", e.getMessage());
        assertEquals(List.of(), compiler.requests());
        assertFalse(Files.exists(root.resolve(".forgegraph")));
    }

    @Test
    void aSourceDirectoryWithNoJavaFilesIsAPlanningError() throws IOException {
        TestProject project = TestProject.chain(root);
        Files.delete(project.sourceFile("model"));

        PlanningException e = assertThrows(PlanningException.class, () -> run());

        assertTrue(e.getMessage().contains("model: no .java files found in [model/src]"), e.getMessage());
    }

    @Test
    void aMissingSourceDirectoryIsCaughtEvenWhenEverythingElseIsCached() throws IOException {
        TestProject project = TestProject.chain(root);
        run();
        deleteTree(root.resolve("core"));

        assertThrows(PlanningException.class, () -> run());
        assertTrue(project.cacheDir().toFile().exists(), "the earlier build's cache is left as it was");
    }

    // ---- affected ----

    @Test
    void affectedListsEveryTransitiveDependentSorted() {
        TestProject.chain(root);
        BuildEngine engine = engine(FakeCompiler.succeeding());

        assertEquals(List.of("cli", "model", "service"), engine.affected("core"));
        assertEquals(List.of("cli", "service"), engine.affected("model"));
        assertEquals(List.of("cli"), engine.affected("service"));
        assertEquals(List.of(), engine.affected("cli"));
    }

    @Test
    void affectedOfADiamondsBaseListsEachTargetOnce() {
        TestProject.diamond(root);

        assertEquals(List.of("left", "right", "top"), engine(FakeCompiler.succeeding()).affected("base"));
    }

    @Test
    void affectedOfADisconnectedTargetIsEmpty() {
        TestProject.disconnected(root);

        assertEquals(List.of(), engine(FakeCompiler.succeeding()).affected("a"));
    }

    @Test
    void affectedNeedsOnlyTheConfigurationNotTheSources() throws IOException {
        TestProject.chain(root);
        deleteTree(root.resolve("core"));
        deleteTree(root.resolve("model"));

        assertEquals(List.of("cli", "service"), engine(FakeCompiler.succeeding()).affected("model"));
    }

    @Test
    void affectedRejectsAnUnknownTargetAndListsTheDefinedOnes() {
        TestProject.chain(root);

        GraphException e = assertThrows(GraphException.class, () -> engine(FakeCompiler.succeeding()).affected("nope"));

        assertEquals("Unknown target 'nope'. Defined targets: cli, core, model, service", e.getMessage());
    }

    @Test
    void affectedRejectsACyclicConfiguration() {
        new TestProject(root).targets("a", "b", "b", "a");

        assertThrows(GraphException.class, () -> engine(FakeCompiler.succeeding()).affected("a"));
    }

    // ---- explain (planFor) ----

    @Test
    void planForReadsTheStateButWritesAndCompilesNothing() throws IOException {
        TestProject project = TestProject.chain(root);
        FakeCompiler compiler = FakeCompiler.succeeding();

        BuildPlan beforeAnyBuild = engine(compiler).planFor("service");
        assertFalse(Files.exists(project.cacheDir()), "explaining must not create the cache");
        assertEquals(Reason.NO_PREVIOUS_BUILD, beforeAnyBuild.decisionFor("service").orElseThrow().reason());

        run();
        byte[] stateBefore = Files.readAllBytes(project.cacheDir().resolve("state.json"));
        project.edit("model", "class model { int x; }");
        BuildPlan afterEdit = engine(compiler).planFor("cli");

        assertEquals(Reason.DEPENDENCY_REBUILT, afterEdit.decisionFor("cli").orElseThrow().reason());
        assertArrayEquals(stateBefore, Files.readAllBytes(project.cacheDir().resolve("state.json")));
        assertEquals(List.of(), compiler.requests(), "planFor itself compiled nothing");
    }

    @Test
    void planForRejectsAnUnknownTarget() {
        TestProject.chain(root);

        GraphException e = assertThrows(GraphException.class, () -> engine(FakeCompiler.succeeding()).planFor("nope"));

        assertTrue(e.getMessage().startsWith("Unknown target 'nope'"), e.getMessage());
    }

    @Test
    void planForReportsProblemsWithTheSources() throws IOException {
        TestProject project = TestProject.chain(root);
        Files.delete(project.sourceFile("core"));

        assertThrows(PlanningException.class, () -> engine(FakeCompiler.succeeding()).planFor("core"));
    }

    // ---- init ----

    @Test
    void initWritesAScaffoldThatIsAValidConfiguration() throws IOException {
        Path file = engine(FakeCompiler.succeeding()).init();

        assertEquals(root.resolve("build.json"), file);
        BuildConfig config = ConfigLoader.load(file);
        assertEquals(1, config.targets().size());
        assertEquals("app", config.targets().get(0).name());
        assertEquals(List.of("src"), config.targets().get(0).sourceDirs());
    }

    @Test
    void initNeverOverwritesAnExistingBuildJson() throws IOException {
        Files.writeString(root.resolve("build.json"), "precious");

        ConfigException e = assertThrows(ConfigException.class, () -> engine(FakeCompiler.succeeding()).init());

        assertTrue(e.getMessage().contains("already exists"), e.getMessage());
        assertEquals("precious", Files.readString(root.resolve("build.json")));
    }

    // ---- status ----

    @Test
    void statusBeforeAnyBuildShowsAnEmptyCache() {
        CacheStatus status = engine(FakeCompiler.succeeding()).status();

        assertFalse(status.cacheDirExists());
        assertEquals(0, status.bytes());
        assertEquals(0, status.files());
        assertEquals(List.of(), status.targets());
    }

    @Test
    void statusAfterABuildListsEveryRecordedTargetAndTheRealCacheSize() throws IOException {
        TestProject.chain(root);
        run();

        CacheStatus status = engine(FakeCompiler.succeeding()).status();

        assertTrue(status.cacheDirExists());
        assertEquals(List.of("cli", "core", "model", "service"), status.targets().stream().map(CacheStatus.Target::name).toList());
        assertTrue(status.targets().stream().allMatch(t -> t.artifactValid() && t.lastStatus().equals("SUCCESS")));
        long expectedBytes = 0;
        int expectedFiles = 0;
        try (Stream<Path> walk = Files.walk(root.resolve(".forgegraph"))) {
            for (Path path : (Iterable<Path>) walk::iterator) {
                if (Files.isRegularFile(path)) {
                    expectedBytes += Files.size(path);
                    expectedFiles++;
                }
            }
        }
        assertEquals(expectedBytes, status.bytes());
        assertEquals(expectedFiles, status.files());
    }

    @Test
    void statusFlagsAnArtifactThatIsGone() throws IOException {
        TestProject.chain(root);
        run();
        deleteTree(root.resolve(".forgegraph/artifacts/model"));

        CacheStatus status = engine(FakeCompiler.succeeding()).status();

        Map<String, Boolean> valid = new TreeMap<>();
        status.targets().forEach(t -> valid.put(t.name(), t.artifactValid()));
        assertEquals(Map.of("cli", true, "core", true, "model", false, "service", true), valid);
    }

    @Test
    void statusSurvivesACorruptOrHandEditedStateFile() throws IOException {
        Files.createDirectories(root.resolve(".forgegraph"));
        Files.writeString(root.resolve(".forgegraph/state.json"), "corrupt {{{");
        assertEquals(List.of(), engine(FakeCompiler.succeeding()).status().targets());

        Files.writeString(root.resolve(".forgegraph/state.json"), """
                {"targets": [{"name": "../x", "fingerprint": "abc", "artifactPath": "artifacts/../x", "lastStatus": "SUCCESS"}]}""");
        CacheStatus status = engine(FakeCompiler.succeeding()).status();

        assertEquals(1, status.targets().size());
        assertFalse(status.targets().get(0).artifactValid(), "a record that cannot be a target has no valid artifact");
    }

    // ---- clean ----

    @Test
    void cleanRemovesTheCacheAndNothingElse() throws IOException {
        TestProject project = TestProject.chain(root);
        run();
        Files.writeString(root.resolve("notes.txt"), "keep me");
        Files.writeString(root.resolve(".forgegraph.backup"), "keep me too");
        Files.createDirectories(root.resolve("elsewhere"));
        Files.writeString(root.resolve("elsewhere/file.txt"), "and me");

        CleanResult result = engine(FakeCompiler.succeeding()).clean();

        assertTrue(result.removed());
        assertTrue(result.filesRemoved() > 0);
        assertFalse(Files.exists(project.cacheDir()));
        assertTrue(Files.isRegularFile(root.resolve("build.json")));
        assertTrue(Files.isRegularFile(project.sourceFile("core")));
        assertEquals("keep me", Files.readString(root.resolve("notes.txt")));
        assertEquals("keep me too", Files.readString(root.resolve(".forgegraph.backup")));
        assertEquals("and me", Files.readString(root.resolve("elsewhere/file.txt")));
    }

    @Test
    void cleanReportsTheNumberOfFilesItRemoved() throws IOException {
        TestProject.chain(root);
        run();
        long files;
        try (Stream<Path> walk = Files.walk(root.resolve(".forgegraph"))) {
            files = walk.filter(Files::isRegularFile).count();
        }

        assertEquals(files, engine(FakeCompiler.succeeding()).clean().filesRemoved());
    }

    @Test
    void cleanWhenThereIsNothingToCleanIsHarmless() {
        TestProject.chain(root);

        CleanResult result = engine(FakeCompiler.succeeding()).clean();

        assertFalse(result.removed());
        assertEquals(0, result.filesRemoved());
    }

    @Test
    void cleanTwiceIsHarmless() {
        TestProject.chain(root);
        run();
        engine(FakeCompiler.succeeding()).clean();

        assertFalse(engine(FakeCompiler.succeeding()).clean().removed());
    }

    @Test
    void afterCleanTheNextBuildIsAFullRebuildFromScratch() {
        TestProject.chain(root);
        run();
        engine(FakeCompiler.succeeding()).clean();

        RunResult result = run();

        assertEquals(List.of("core", "model", "service", "cli"), targetsIn(result, TaskState.SUCCESS));
        assertEquals(Reason.NO_PREVIOUS_BUILD, decision(result, "core").reason());
    }

    @Test
    void cleanNeverFollowsALinkOutOfTheProject() throws IOException {
        assumeFalse(System.getProperty("os.name").toLowerCase().contains("win"), "symbolic links need privileges on Windows");
        TestProject.chain(root);
        Path outside = Files.createDirectories(root.resolve("outside"));
        Files.writeString(outside.resolve("precious.txt"), "do not delete");
        Files.createSymbolicLink(root.resolve(".forgegraph"), outside);

        CleanResult result = engine(FakeCompiler.succeeding()).clean();

        assertTrue(result.removed());
        assertFalse(Files.exists(root.resolve(".forgegraph"), LinkOption.NOFOLLOW_LINKS), "the link itself is gone");
        assertEquals("do not delete", Files.readString(outside.resolve("precious.txt")), "what it pointed at is untouched");
    }

    // ---- determinism ----

    @Test
    void repeatedUnchangedRunsGiveIdenticalReports() {
        TestProject.chain(root);
        run();

        RunResult first = run();
        for (int i = 0; i < 10; i++) {
            assertEquals(first.reports(), run().reports(), "run " + i);
        }
    }

    @Test
    void theSameProjectInTwoDirectoriesGivesIdenticalReports(@TempDir Path other) {
        TestProject.diamond(root);
        TestProject.diamond(other);

        RunResult one = run();
        RunResult two = new BuildEngine(other, FakeCompiler.succeeding(), 4).run();

        assertEquals(one.reports(), two.reports(), "fingerprints depend on relative paths, not on where the project is");
    }

    @Test
    void theResultDoesNotDependOnTheAmountOfConcurrency(@TempDir Path other) {
        TestProject.diamond(root);
        TestProject.diamond(other);
        TargetCompiler failingLeft = FakeCompiler.failingFor("left");

        RunResult sequential = new BuildEngine(root, failingLeft, 1).run();
        RunResult parallel = new BuildEngine(other, FakeCompiler.failingFor("left"), 8).run();

        assertEquals(sequential.reports().stream().map(r -> r.target() + r.state() + r.blockedBy()).toList(),
                parallel.reports().stream().map(r -> r.target() + r.state() + r.blockedBy()).toList());
    }

    @Test
    void artifactsForEveryTargetAreValidAfterASuccessfulRun() {
        TestProject.diamond(root);
        run();

        ArtifactCache cache = new ArtifactCache(root.resolve(".forgegraph"));
        for (String target : new TreeSet<>(List.of("base", "left", "right", "top"))) {
            assertTrue(Files.isDirectory(cache.artifactDir(target)), target);
        }
        assertEquals(PlanAction.SKIP, run().plan().decisionFor("top").orElseThrow().action());
    }
}
