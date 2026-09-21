package com.forgegraph.audit;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeFalse;

import com.forgegraph.cache.BuildState;
import com.forgegraph.cache.StateStore;
import com.forgegraph.cache.TargetRecord;
import com.forgegraph.cli.Cli;
import com.forgegraph.compile.CompileResult;
import com.forgegraph.config.ConfigException;
import com.forgegraph.config.ConfigLoader;
import com.forgegraph.engine.BuildEngine;
import com.forgegraph.engine.FakeCompiler;
import com.forgegraph.engine.RunResult;
import com.forgegraph.engine.TestProject;
import com.forgegraph.exec.TaskState;
import com.forgegraph.explain.TargetReport;
import com.forgegraph.graph.CycleDetector;
import com.forgegraph.graph.DependencyGraph;
import com.forgegraph.graph.GraphException;
import com.forgegraph.graph.TopologicalSorter;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/**
 * One regression test per defect found by the Phase 7 audit. Each was written first and confirmed to fail against
 * the code as it was, then the defect was fixed.
 */
@Timeout(value = 120, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class DefectRegressionTest {

    @TempDir
    Path root;

    private static boolean windows() {
        return System.getProperty("os.name").toLowerCase().contains("win");
    }

    private static String twoTargets(String first, String second) {
        return "{\"targets\": [{\"name\": \"" + first + "\", \"sourceDirs\": [\"a\"]}, "
                + "{\"name\": \"" + second + "\", \"sourceDirs\": [\"b\"]}]}";
    }

    // =====================================================================================================
    // DEFECT 1: target names that differ only by letter case shared one artifact directory on case-insensitive
    // filesystems (macOS, Windows), so the build failed there, on every run, with a confusing storage error.
    // =====================================================================================================

    @ParameterizedTest(name = "{0} / {1}")
    @CsvSource({"Core,core", "core,CORE", "a-B,A-b", "App1,app1", "x.Y,X.y"})
    void targetNamesThatDifferOnlyByCaseAreRejectedOnEveryPlatform(String first, String second) {
        ConfigException e = assertThrows(ConfigException.class, () -> ConfigLoader.parse(twoTargets(first, second)));

        assertTrue(e.getMessage().contains("differ only by letter case"), e.getMessage());
        assertTrue(e.getMessage().contains("'" + first + "'") && e.getMessage().contains("'" + second + "'"), e.getMessage());
    }

    @Test
    void exactDuplicatesStillGetTheirOwnMessage() {
        ConfigException e = assertThrows(ConfigException.class, () -> ConfigLoader.parse(twoTargets("core", "core")));

        assertTrue(e.getMessage().startsWith("Duplicate target name 'core'"), e.getMessage());
    }

    @Test
    void similarButDistinctNamesAreStillAccepted() {
        String json = """
                {"targets": [
                  {"name": "core",   "sourceDirs": ["a"]}, {"name": "core2",  "sourceDirs": ["b"]},
                  {"name": "Core-b", "sourceDirs": ["c"]}, {"name": "core.b", "sourceDirs": ["d"]},
                  {"name": "core_b", "sourceDirs": ["e"]}]}""";

        assertEquals(5, ConfigLoader.parse(json).targets().size());
    }

    @Test
    void aCaseCollidingProjectIsAnInvalidConfigurationAndNothingIsBuilt() {
        new TestProject(root).config(twoTargets("Core", "core"));
        FakeCompiler compiler = FakeCompiler.succeeding();
        ByteArrayOutputStream err = new ByteArrayOutputStream();

        int code = new Cli(new BuildEngine(root, compiler, 4), new PrintStream(new ByteArrayOutputStream()),
                new PrintStream(err, true, StandardCharsets.UTF_8)).run("run");

        assertEquals(Cli.EXIT_INVALID, code);
        assertTrue(err.toString(StandardCharsets.UTF_8).startsWith("Error: Target names 'Core' and 'core' differ only by letter case"));
        assertEquals(List.of(), compiler.requests());
        assertFalse(Files.exists(root.resolve(".forgegraph")));
    }

    // =====================================================================================================
    // DEFECT 2: StateStore.save followed a pre-existing state.json.tmp symbolic link and overwrote whatever it
    // pointed at, so a planted link made "build run" destroy an arbitrary file.
    // =====================================================================================================

    private static BuildState oneRecord() {
        return BuildState.empty().with(new TargetRecord("core", "abc123", "artifacts/core", TargetRecord.Status.SUCCESS));
    }

    @Test
    void aPlantedSymlinkAtTheTempFileDoesNotLetSaveOverwriteItsTarget() throws IOException {
        assumeFalse(windows(), "symbolic links need privileges on Windows");
        Path cache = Files.createDirectories(root.resolve(".forgegraph"));
        Path victim = root.resolve("victim.txt");
        Files.writeString(victim, "PRECIOUS USER DATA");
        Files.createSymbolicLink(cache.resolve("state.json.tmp"), victim);

        new StateStore(cache).save(oneRecord());

        assertEquals("PRECIOUS USER DATA", Files.readString(victim), "the file behind the link must be untouched");
        assertEquals(oneRecord(), new StateStore(cache).load(), "and the state must still have been saved");
        assertTrue(Files.isRegularFile(cache.resolve("state.json"), java.nio.file.LinkOption.NOFOLLOW_LINKS));
        assertFalse(Files.exists(cache.resolve("state.json.tmp"), java.nio.file.LinkOption.NOFOLLOW_LINKS), "no leftover");
    }

    @Test
    void aDanglingSymlinkAtTheTempFileDoesNotCreateAFileElsewhere() throws IOException {
        assumeFalse(windows(), "symbolic links need privileges on Windows");
        Path cache = Files.createDirectories(root.resolve(".forgegraph"));
        Path notThere = root.resolve("created-through-a-dangling-link.txt");
        Files.createSymbolicLink(cache.resolve("state.json.tmp"), notThere);

        new StateStore(cache).save(oneRecord());

        assertFalse(Files.exists(notThere), "save must not have created a file outside the cache directory");
        assertEquals(oneRecord(), new StateStore(cache).load());
    }

    @Test
    void aSymlinkToADirectoryAtTheTempFileIsReplacedNotFollowed() throws IOException {
        assumeFalse(windows(), "symbolic links need privileges on Windows");
        Path cache = Files.createDirectories(root.resolve(".forgegraph"));
        Path outside = Files.createDirectories(root.resolve("outside"));
        Files.createSymbolicLink(cache.resolve("state.json.tmp"), outside);

        new StateStore(cache).save(oneRecord());

        try (var entries = Files.list(outside)) {
            assertEquals(0, entries.count(), "nothing may be written into the directory behind the link");
        }
        assertEquals(oneRecord(), new StateStore(cache).load());
    }

    @Test
    void aSymlinkedStateFileIsReplacedByARealFileAndItsTargetIsLeftAlone() throws IOException {
        assumeFalse(windows(), "symbolic links need privileges on Windows");
        Path cache = Files.createDirectories(root.resolve(".forgegraph"));
        Path victim = root.resolve("victim.txt");
        Files.writeString(victim, "PRECIOUS");
        Files.createSymbolicLink(cache.resolve("state.json"), victim);

        new StateStore(cache).save(oneRecord());

        assertEquals("PRECIOUS", Files.readString(victim));
        assertTrue(Files.isRegularFile(cache.resolve("state.json"), java.nio.file.LinkOption.NOFOLLOW_LINKS));
        assertEquals(oneRecord(), new StateStore(cache).load());
    }

    @Test
    void aTempPathThatCannotBeClearedFailsTheSaveAndKeepsTheOldState() throws IOException {
        Path cache = Files.createDirectories(root.resolve(".forgegraph"));
        StateStore store = new StateStore(cache);
        store.save(oneRecord());
        byte[] before = Files.readAllBytes(cache.resolve("state.json"));
        Files.createDirectories(cache.resolve("state.json.tmp"));
        Files.writeString(cache.resolve("state.json.tmp/occupied"), "x"); // a non-empty directory cannot be replaced

        assertThrows(UncheckedIOException.class, () -> store.save(BuildState.empty()));

        assertArrayEquals(before, Files.readAllBytes(cache.resolve("state.json")));
    }

    // =====================================================================================================
    // DEFECT 3: a source file edited while its target was compiling was fingerprinted before the edit but compiled
    // after it. Once the edit was undone the fingerprint matched again, and the artifact built from the edited
    // source was reused.
    // =====================================================================================================

    /** A compiler that, when it reaches {@code target}, lets the "user" edit that target's source first. */
    private static FakeCompiler editingWhileCompiling(String target, Path sourceFile, String newContent) {
        return FakeCompiler.of(request -> {
            try {
                if (FakeCompiler.targetOf(request).equals(target)) {
                    Files.writeString(sourceFile, newContent);
                }
                Files.writeString(request.outputDir().resolve("S.class"),
                        "compiled from: " + Files.readString(request.sources().get(0)));
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
            return new CompileResult(0, "", List.of("fake-javac"));
        });
    }

    private static TargetReport report(RunResult result, String target) {
        return result.reports().stream().filter(r -> r.target().equals(target)).findFirst().orElseThrow();
    }

    @Test
    void aSourceEditedWhileItsTargetCompilesIsNotRecordedAsBuiltFromTheOriginal() throws IOException {
        TestProject project = TestProject.chain(root);
        String original = Files.readString(project.sourceFile("core"));

        RunResult raced = new BuildEngine(root, editingWhileCompiling("core", project.sourceFile("core"),
                "class core { int editedDuringTheBuild; }"), 1).run();

        assertEquals(TaskState.FAILED, report(raced, "core").state());
        assertTrue(report(raced, "core").failure().contains("changed while"), report(raced, "core").failure());
        assertEquals(List.of("model", "service", "cli"), raced.reports().stream()
                .filter(r -> r.state() == TaskState.BLOCKED).map(TargetReport::target).toList());
        assertFalse(Files.exists(root.resolve(".forgegraph/artifacts/core")), "the stale build must not be promoted");
        assertFalse(Files.exists(root.resolve(".forgegraph/staging/core")));

        // The user undoes the edit. Before the fix this was a cache hit on an artifact of the EDITED source.
        Files.writeString(project.sourceFile("core"), original);
        RunResult after = new BuildEngine(root, FakeCompiler.succeeding(), 1).run();

        assertEquals(TaskState.SUCCESS, report(after, "core").state(), "core must be built, not reused");
        assertEquals("compiled: " + original, Files.readString(root.resolve(".forgegraph/artifacts/core/S.class")));
    }

    @Test
    void aRaceDuringARebuildLeavesThePreviousArtifactValidAndReusableForItsOwnSource() throws IOException {
        TestProject project = TestProject.chain(root);
        String v1 = Files.readString(project.sourceFile("core"));
        new BuildEngine(root, FakeCompiler.succeeding(), 1).run();
        byte[] artifactV1 = Files.readAllBytes(root.resolve(".forgegraph/artifacts/core/S.class"));
        project.edit("core", "class core { int v2; }");

        RunResult raced = new BuildEngine(root, editingWhileCompiling("core", project.sourceFile("core"),
                "class core { int v3; }"), 1).run();

        assertEquals(TaskState.FAILED, report(raced, "core").state());
        assertArrayEquals(artifactV1, Files.readAllBytes(root.resolve(".forgegraph/artifacts/core/S.class")),
                "the previous artifact must survive");

        // Back to v1: the surviving v1 artifact is genuinely v1, so reusing it is correct.
        Files.writeString(project.sourceFile("core"), v1);
        RunResult reverted = new BuildEngine(root, FakeCompiler.succeeding(), 1).run();

        assertEquals(TaskState.SKIPPED, report(reverted, "core").state());
        assertArrayEquals(artifactV1, Files.readAllBytes(root.resolve(".forgegraph/artifacts/core/S.class")));
    }

    @Test
    void aSourceDeletedWhileItsTargetCompilesIsAFailureNotACrash() throws IOException {
        TestProject project = TestProject.chain(root);
        TargetCompilerHolder holder = new TargetCompilerHolder(project.sourceFile("core"));

        RunResult result = new BuildEngine(root, holder.deletingWhileCompiling(), 1).run();

        assertEquals(TaskState.FAILED, report(result, "core").state());
        assertFalse(Files.exists(root.resolve(".forgegraph/artifacts/core")));
    }

    @Test
    void aFileAddedWhileCompilingIsNotACompilationInput() throws IOException {
        TestProject project = TestProject.chain(root);
        FakeCompiler adding = FakeCompiler.of(request -> {
            try {
                if (FakeCompiler.targetOf(request).equals("core")) {
                    Files.writeString(project.sourceFile("core").resolveSibling("Added.java"), "class Added {}");
                }
                Files.writeString(request.outputDir().resolve("S.class"), "ok");
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
            return new CompileResult(0, "", List.of("fake-javac"));
        });

        RunResult result = new BuildEngine(root, adding, 1).run();

        assertEquals(TaskState.SUCCESS, report(result, "core").state(),
                "the new file was not compiled, so the artifact still matches the fingerprint it is recorded under");
        // ...and the next run notices the new file and rebuilds.
        assertEquals(TaskState.SUCCESS, report(new BuildEngine(root, FakeCompiler.succeeding(), 1).run(), "core").state());
    }

    private record TargetCompilerHolder(Path file) {
        FakeCompiler deletingWhileCompiling() {
            return FakeCompiler.of(request -> {
                try {
                    if (FakeCompiler.targetOf(request).equals("core")) {
                        Files.delete(file);
                    }
                    Files.writeString(request.outputDir().resolve("S.class"), "ok");
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
                return new CompileResult(0, "", List.of("fake-javac"));
            });
        }
    }

    // =====================================================================================================
    // DEFECT 4: CycleDetector recursed once per level of the dependency chain, so a cycle at the end of a long
    // chain threw StackOverflowError out of Cli.run and killed the process with the "build failed" exit code.
    // =====================================================================================================

    private static Map<String, List<String>> ring(int size) {
        Map<String, List<String>> edges = new LinkedHashMap<>();
        for (int i = 0; i < size; i++) {
            edges.put(name(i), List.of(name((i + 1) % size)));
        }
        return edges;
    }

    private static String name(int i) {
        return String.format("t%06d", i);
    }

    @Test
    void aVeryLongCycleIsFoundAndReportedInFull() {
        int size = 100_000;

        List<String> cycle = CycleDetector.findCycle(new DependencyGraph(ring(size))).orElseThrow();

        assertEquals(size + 1, cycle.size());
        assertEquals(name(0), cycle.get(0));
        assertEquals(name(0), cycle.get(size));
        assertEquals(name(1), cycle.get(1));
        assertEquals(name(size - 1), cycle.get(size - 1));
    }

    @Test
    void aVeryLongAcyclicChainIsNotACycleAndSortsInOrder() {
        Map<String, List<String>> chain = new LinkedHashMap<>();
        int size = 100_000;
        for (int i = 0; i < size; i++) {
            chain.put(name(i), i == 0 ? List.of() : List.of(name(i - 1)));
        }
        DependencyGraph graph = new DependencyGraph(chain);

        assertTrue(CycleDetector.findCycle(graph).isEmpty());
        List<String> order = TopologicalSorter.sort(graph);
        assertEquals(size, order.size());
        assertEquals(name(0), order.get(0));
        assertEquals(name(size - 1), order.get(size - 1));
    }

    @Test
    void sortingAVeryLongCycleThrowsAGraphExceptionNotAStackOverflow() {
        GraphException e = assertThrows(GraphException.class, () -> TopologicalSorter.sort(new DependencyGraph(ring(50_000))));

        assertEquals(50_001, e.cyclePath().size());
    }

    @Test
    void theCommandLineReportsAVeryLongCycleAsAnInvalidConfigurationInsteadOfCrashing() throws IOException {
        int size = 30_000;
        StringBuilder json = new StringBuilder("{\"targets\": [");
        for (int i = 0; i < size; i++) {
            json.append(i == 0 ? "" : ",").append("{\"name\":\"").append(name(i)).append("\",\"sourceDirs\":[\"s\"],\"dependencies\":[\"")
                    .append(name((i + 1) % size)).append("\"]}");
        }
        Files.writeString(root.resolve("build.json"), json.append("]}").toString());
        ByteArrayOutputStream err = new ByteArrayOutputStream();

        int code = new Cli(new BuildEngine(root, FakeCompiler.succeeding(), 4), new PrintStream(new ByteArrayOutputStream()),
                new PrintStream(err, true, StandardCharsets.UTF_8)).run("run");

        assertEquals(Cli.EXIT_INVALID, code);
        assertTrue(err.toString(StandardCharsets.UTF_8).startsWith("Error: Cyclic dependency detected: " + name(0) + " -> " + name(1)));
    }

    // =====================================================================================================
    // DEFECT 5: a key that appeared twice in one JSON object was silently resolved to the last value, so a
    // duplicated "dependencies" (for instance after a merge) silently dropped a dependency.
    // =====================================================================================================

    @ParameterizedTest(name = "{0}")
    @CsvSource(delimiter = '|', value = {
            "duplicate dependencies|{\"targets\": [{\"name\": \"a\", \"sourceDirs\": [\"x\"], \"dependencies\": [\"b\"], \"dependencies\": []}, {\"name\": \"b\", \"sourceDirs\": [\"y\"]}]}|dependencies",
            "duplicate sourceDirs|{\"targets\": [{\"name\": \"a\", \"sourceDirs\": [\"x\"], \"sourceDirs\": [\"z\"]}]}|sourceDirs",
            "duplicate name|{\"targets\": [{\"name\": \"a\", \"name\": \"b\", \"sourceDirs\": [\"x\"]}]}|name",
            "duplicate root key|{\"targets\": [], \"targets\": []}|targets",
            "same value twice|{\"targets\": [{\"name\": \"a\", \"sourceDirs\": [\"x\"], \"compilerFlags\": [], \"compilerFlags\": []}]}|compilerFlags",
            "escaped spelling of the same key|{\"targets\": [{\"name\": \"a\", \"na\\u006de\": \"b\", \"sourceDirs\": [\"x\"]}]}|name"})
    void aKeyRepeatedInOneObjectIsRejectedInsteadOfSilentlyTakingTheLastValue(String description, String json, String key) {
        ConfigException e = assertThrows(ConfigException.class, () -> ConfigLoader.parse(json));

        assertTrue(e.getMessage().contains("duplicate key '" + key + "'"), e.getMessage());
    }

    @Test
    void theSameKeyInDifferentObjectsIsFine() {
        String json = """
                {"targets": [
                  {"name": "a", "sourceDirs": ["x"], "dependencies": [], "compilerFlags": ["-g"]},
                  {"name": "b", "sourceDirs": ["y"], "dependencies": ["a"], "compilerFlags": ["-g"]}]}""";

        assertEquals(2, ConfigLoader.parse(json).targets().size());
    }

    @Test
    void theDuplicateKeyMessageSaysWhereItIs() {
        ConfigException e = assertThrows(ConfigException.class, () -> ConfigLoader.parse(
                "{\"targets\": [{\"name\": \"a\", \"sourceDirs\": [\"x\"]}, {\"name\": \"b\", \"sourceDirs\": [\"y\"], \"name\": \"c\"}]}"));

        assertTrue(e.getMessage().contains("$.targets[1].name"), e.getMessage());
    }

    @Test
    void aDroppedDependencyCanNoLongerHideBehindADuplicateKey() throws IOException {
        new TestProject(root).config("""
                {"targets": [{"name": "a", "sourceDirs": ["a"], "dependencies": ["b"], "dependencies": []},
                             {"name": "b", "sourceDirs": ["b"]}]}""");
        ByteArrayOutputStream err = new ByteArrayOutputStream();

        int code = new Cli(new BuildEngine(root, FakeCompiler.succeeding(), 4), new PrintStream(new ByteArrayOutputStream()),
                new PrintStream(err, true, StandardCharsets.UTF_8)).run("affected", "b");

        assertEquals(Cli.EXIT_INVALID, code);
        assertNotEquals("", err.toString(StandardCharsets.UTF_8));
        assertTrue(new ArrayList<>(List.of(err.toString(StandardCharsets.UTF_8).split("\n"))).get(0).contains("duplicate key"));
    }
}
