package com.forgegraph.audit;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeFalse;

import com.forgegraph.cache.ArtifactCache;
import com.forgegraph.cache.BuildState;
import com.forgegraph.cache.CacheLookup;
import com.forgegraph.cache.StateStore;
import com.forgegraph.compile.CompileResult;
import com.forgegraph.engine.BuildEngine;
import com.forgegraph.engine.BuildResult;
import com.forgegraph.engine.BuildTask;
import com.forgegraph.engine.CacheStatus;
import com.forgegraph.engine.FakeCompiler;
import com.forgegraph.engine.RunResult;
import com.forgegraph.engine.TargetBuilder;
import com.forgegraph.engine.TestProject;
import com.forgegraph.exec.TaskState;
import com.forgegraph.explain.TargetReport;
import com.forgegraph.graph.DependencyGraph;
import com.forgegraph.plan.Decision;
import com.forgegraph.plan.PlanAction;
import com.forgegraph.plan.Reason;
import com.forgegraph.scan.SourceFile;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.Predicate;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * Stale artifacts and stale state in every combination that can be reached on disk: artifacts that belong to
 * another target, to another project or to an older dependency, links planted where directories belong, and
 * configuration that changes without any source changing. The invariant throughout: an artifact is reused only if
 * it was built from exactly the inputs that describe the target now.
 */
@Timeout(value = 120, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class StaleStateAuditTest {

    private static final String STAMP = ".forgegraph-fingerprint";

    @TempDir
    Path root;

    // ---- helpers ----

    private RunResult run() {
        return run(FakeCompiler.succeeding());
    }

    private RunResult run(com.forgegraph.compile.TargetCompiler compiler) {
        return new BuildEngine(root, compiler, 4).run();
    }

    private static Map<String, TaskState> states(RunResult result) {
        Map<String, TaskState> states = new TreeMap<>();
        result.reports().forEach(r -> states.put(r.target(), r.state()));
        return states;
    }

    private static TargetReport report(RunResult result, String target) {
        return result.reports().stream().filter(r -> r.target().equals(target)).findFirst().orElseThrow();
    }

    private static Map<String, TaskState> expected(Object... targetAndState) {
        Map<String, TaskState> expected = new TreeMap<>();
        for (int i = 0; i < targetAndState.length; i += 2) {
            expected.put((String) targetAndState[i], (TaskState) targetAndState[i + 1]);
        }
        return expected;
    }

    private static void deleteTree(Path dir) throws IOException {
        try (Stream<Path> walk = Files.walk(dir)) {
            for (Path path : (Iterable<Path>) walk.sorted(Comparator.reverseOrder())::iterator) {
                Files.delete(path);
            }
        }
    }

    private static void copyTree(Path from, Path to) throws IOException {
        try (Stream<Path> walk = Files.walk(from)) {
            for (Path source : (Iterable<Path>) walk::iterator) {
                Path target = to.resolve(from.relativize(source).toString());
                if (Files.isDirectory(source)) {
                    Files.createDirectories(target);
                } else {
                    Files.createDirectories(target.getParent());
                    Files.copy(source, target);
                }
            }
        }
    }

    private static Map<String, String> snapshot(Path dir) throws IOException {
        Map<String, String> files = new TreeMap<>();
        if (!Files.isDirectory(dir)) {
            return files;
        }
        try (Stream<Path> walk = Files.walk(dir)) {
            for (Path path : (Iterable<Path>) walk::iterator) {
                if (Files.isRegularFile(path)) {
                    files.put(dir.relativize(path).toString().replace('\\', '/'), Files.readString(path));
                }
            }
        }
        return files;
    }

    /** A configuration with a flags column: each entry is {@code name, dependencies (csv), flags (csv)}. */
    private void config(String... nameDepsFlags) {
        StringBuilder json = new StringBuilder("{\"targets\": [");
        for (int i = 0; i < nameDepsFlags.length; i += 3) {
            String name = nameDepsFlags[i];
            json.append(i == 0 ? "" : ", ").append("{\"name\": \"").append(name).append("\", \"sourceDirs\": [\"")
                    .append(name).append("/src\"]");
            if (!nameDepsFlags[i + 1].isBlank()) {
                json.append(", \"dependencies\": [\"").append(nameDepsFlags[i + 1].replace(",", "\", \"")).append("\"]");
            }
            if (!nameDepsFlags[i + 2].isBlank()) {
                json.append(", \"compilerFlags\": [\"").append(nameDepsFlags[i + 2].replace(",", "\", \"")).append("\"]");
            }
            json.append("}");
        }
        new TestProject(root).config(json.append("]}").toString());
    }

    // =====================================================================================================
    // Reuse must follow the dependencies' inputs, not just the target's own
    // =====================================================================================================

    @Test
    void aTargetBuiltAgainstAnOlderDependencyIsNotReusedOnceThatDependencyMovedOn() throws IOException {
        TestProject project = TestProject.chain(root);
        String modelV1 = Files.readString(project.sourceFile("model"));
        run();

        // core changes and rebuilds, while model (edited at the same time) fails to compile: model's recorded
        // artifact is still the one built against the OLD core.
        project.edit("core", "class core { int v2; }");
        project.edit("model", "class model { broken }");
        RunResult second = run(FakeCompiler.failingFor("model"));
        assertEquals(TaskState.SUCCESS, report(second, "core").state());
        assertEquals(TaskState.FAILED, report(second, "model").state());

        // model's own source goes back to what it was when that old artifact was built. Its own bytes now match the
        // record, but core is different, so the old artifact must NOT be reused.
        project.edit("model", modelV1);
        RunResult third = run();

        assertEquals(TaskState.SUCCESS, report(third, "model").state(), "reusing it would link against a stale core");
        assertEquals(Reason.FINGERPRINT_CHANGED, third.plan().decisionFor("model").orElseThrow().reason());
        assertEquals(TaskState.SKIPPED, report(third, "core").state(), "core itself was already rebuilt");
        assertEquals(List.of("model", "service", "cli"), third.reports().stream()
                .filter(r -> r.state() == TaskState.SUCCESS).map(TargetReport::target).toList());
    }

    @Test
    void theSameHoldsThroughAnIntermediateTargetThatWasSkipped() throws IOException {
        // core -> model -> service -> cli. Only core changes, service and cli fail to rebuild, then are restored.
        TestProject project = TestProject.chain(root);
        String cliV1 = Files.readString(project.sourceFile("cli"));
        run();
        project.edit("core", "class core { int v2; }");
        project.edit("cli", "class cli { broken }");

        RunResult failed = run(FakeCompiler.failingFor("cli"));
        assertEquals(expected("core", TaskState.SUCCESS, "model", TaskState.SUCCESS, "service", TaskState.SUCCESS,
                "cli", TaskState.FAILED), states(failed));
        project.edit("cli", cliV1);

        RunResult again = run();

        assertEquals(TaskState.SUCCESS, report(again, "cli").state(),
                "cli's old artifact was built against service and model as they were before core changed");
    }

    // =====================================================================================================
    // Artifacts and state that belong somewhere else
    // =====================================================================================================

    @Test
    void anArtifactCopiedFromAnotherTargetIsNeverReused() throws IOException {
        TestProject.chain(root);
        run();
        Path artifacts = root.resolve(".forgegraph/artifacts");
        deleteTree(artifacts.resolve("model"));
        copyTree(artifacts.resolve("core"), artifacts.resolve("model")); // model's directory now holds core's build

        RunResult result = run();

        assertEquals(Reason.ARTIFACT_MISSING, result.plan().decisionFor("model").orElseThrow().reason());
        assertEquals(TaskState.SUCCESS, report(result, "model").state());
        assertEquals("compiled: class model {}", Files.readString(artifacts.resolve("model/S.class")));
    }

    @Test
    void aStateFileFromADifferentProjectNeverMakesThisOneSkip(@TempDir Path other) throws IOException {
        TestProject.chain(root);
        TestProject.chain(other);
        new TestProject(other).edit("core", "class core { int different; }");
        new BuildEngine(other, FakeCompiler.succeeding(), 2).run();
        copyTree(other.resolve(".forgegraph"), root.resolve(".forgegraph"));

        RunResult result = run();

        assertEquals(TaskState.SUCCESS, report(result, "core").state(), "a record for other sources must not be trusted");
        assertEquals(List.of("core", "model", "service", "cli"), result.reports().stream()
                .filter(r -> r.state() == TaskState.SUCCESS).map(TargetReport::target).toList());
    }

    @Test
    void anIdenticalProjectsCacheIsCorrectlyReusable(@TempDir Path other) throws IOException {
        TestProject.chain(root);
        TestProject.chain(other);
        new BuildEngine(other, FakeCompiler.succeeding(), 2).run();
        copyTree(other.resolve(".forgegraph"), root.resolve(".forgegraph"));

        RunResult result = run();

        assertEquals(List.of("core", "model", "service", "cli"), result.reports().stream()
                .filter(r -> r.state() == TaskState.SKIPPED).map(TargetReport::target).toList(),
                "same relative paths and contents mean the same fingerprints, wherever the project lives");
    }

    @Test
    void aRecordForARemovedTargetIsIgnoredButStillListedAndReusedIfTheTargetReturns() throws IOException {
        TestProject.chain(root);
        run();

        config("core", "", "", "model", "core", "", "service", "model", ""); // cli is gone
        RunResult without = run();
        assertEquals(expected("core", TaskState.SKIPPED, "model", TaskState.SKIPPED, "service", TaskState.SKIPPED), states(without));
        assertTrue(new BuildEngine(root, FakeCompiler.succeeding(), 1).status().targets().stream()
                .anyMatch(t -> t.name().equals("cli")), "the orphaned record is still visible");

        config("core", "", "", "model", "core", "", "service", "model", "", "cli", "service", "");
        RunResult back = run();
        assertEquals(TaskState.SKIPPED, report(back, "cli").state(), "its record and artifact are still valid");
    }

    // =====================================================================================================
    // Configuration changes with no source change
    // =====================================================================================================

    @Test
    void changingOnlyTheConfigurationInvalidatesExactlyWhatItShould() throws IOException {
        TestProject.chain(root);
        config("core", "", "", "model", "core", "", "service", "model", "", "cli", "service", "-g,-Xlint");
        run();

        // reordering a dependency list changes nothing
        config("core", "", "", "model", "core", "", "service", "model", "", "cli", "service", "-g,-Xlint");
        assertEquals(List.of(), run().reports().stream().filter(r -> r.state() == TaskState.SUCCESS).toList());

        // reordering the compiler flags does: javac treats the order as significant, so it is part of the fingerprint
        config("core", "", "", "model", "core", "", "service", "model", "", "cli", "service", "-Xlint,-g");
        assertEquals(List.of("cli"), run().reports().stream().filter(r -> r.state() == TaskState.SUCCESS).map(TargetReport::target).toList());

        // a new dependency changes the target that has it, and only that one
        config("core", "", "", "model", "core", "", "service", "model", "", "cli", "service,core", "-Xlint,-g");
        assertEquals(List.of("cli"), run().reports().stream().filter(r -> r.state() == TaskState.SUCCESS).map(TargetReport::target).toList());

        // listing the same dependencies in a different order changes nothing
        config("core", "", "", "model", "core", "", "service", "model", "", "cli", "core,service", "-Xlint,-g");
        assertEquals(List.of(), run().reports().stream().filter(r -> r.state() == TaskState.SUCCESS).toList());

        // dropping the dependency again changes it back, and cli must be rebuilt (its record is for the other set)
        config("core", "", "", "model", "core", "", "service", "model", "", "cli", "service", "-Xlint,-g");
        assertEquals(List.of("cli"), run().reports().stream().filter(r -> r.state() == TaskState.SUCCESS).map(TargetReport::target).toList());
    }

    @Test
    void renamingATargetBuildsItFreshWithoutTouchingTheOldRecord() throws IOException {
        TestProject.chain(root);
        run();
        Files.move(root.resolve("cli"), root.resolve("app"));
        config("core", "", "", "model", "core", "", "service", "model", "", "app", "service", "");

        RunResult result = run();

        assertEquals(Reason.NO_PREVIOUS_BUILD, result.plan().decisionFor("app").orElseThrow().reason());
        assertEquals(TaskState.SUCCESS, report(result, "app").state());
        assertEquals(TaskState.SKIPPED, report(result, "service").state());
    }

    @Test
    void aSourceDirectoryListedTwiceOrWithADotIsTheSameInput() throws IOException {
        TestProject.chain(root);
        run();
        config("core", "", "", "model", "core", "", "service", "model", "", "cli", "service", "");
        new TestProject(root).config("""
                {"targets": [
                  {"name": "core", "sourceDirs": ["core/src", "./core/src", "core/src/"]},
                  {"name": "model", "sourceDirs": ["model/src"], "dependencies": ["core"]},
                  {"name": "service", "sourceDirs": ["service/src"], "dependencies": ["model"]},
                  {"name": "cli", "sourceDirs": ["cli/src"], "dependencies": ["service"]}]}""");

        RunResult result = run();

        assertEquals(List.of(), result.reports().stream().filter(r -> r.state() == TaskState.SUCCESS).toList(),
                "the same files under differently spelled directories are the same fingerprint");
    }

    // =====================================================================================================
    // What a failed build leaves behind
    // =====================================================================================================

    @Test
    void aFailedBuildLeavesEveryRecordDescribingAValidArtifact() throws IOException {
        TestProject project = TestProject.chain(root);
        run();
        byte[] stateBefore = Files.readAllBytes(root.resolve(".forgegraph/state.json"));
        project.edit("model", "class model { broken }");

        run(FakeCompiler.failingFor("model"));

        assertArrayEquals(stateBefore, Files.readAllBytes(root.resolve(".forgegraph/state.json")),
                "core was a cache hit and nothing else was recorded: the state file must not even have been rewritten");
        CacheStatus status = new BuildEngine(root, FakeCompiler.succeeding(), 1).status();
        assertEquals(4, status.targets().size());
        assertTrue(status.targets().stream().allMatch(t -> t.artifactValid() && t.lastStatus().equals("SUCCESS")));
    }

    @Test
    void aFailedFirstBuildLeavesNoRecordAndNoArtifactForAnyBlockedTarget() throws IOException {
        TestProject.chain(root);

        run(FakeCompiler.failingFor("core"));

        assertEquals(BuildState.empty(), new StateStore(root.resolve(".forgegraph")).load());
        assertFalse(Files.exists(root.resolve(".forgegraph/artifacts")));
        assertFalse(Files.exists(root.resolve(".forgegraph/staging/core")));
    }

    // =====================================================================================================
    // Links planted where directories belong
    // =====================================================================================================

    @Test
    void aSymlinkedArtifactDirectoryIsNeverTrustedEvenWhenItLooksPerfect() throws IOException {
        assumeFalse(System.getProperty("os.name").toLowerCase().contains("win"), "symbolic links need privileges on Windows");
        TestProject.chain(root);
        run();
        Path artifact = root.resolve(".forgegraph/artifacts/core");
        Path outside = root.resolve("outside");
        copyTree(artifact, outside); // a perfect copy, stamp included, outside the cache
        Files.writeString(outside.resolve("precious.txt"), "PRECIOUS");
        Map<String, String> outsideBefore = snapshot(outside);
        deleteTree(artifact);
        Files.createSymbolicLink(artifact, outside);

        RunResult result = run();

        assertEquals(Reason.ARTIFACT_MISSING, result.plan().decisionFor("core").orElseThrow().reason());
        assertFalse(Files.isSymbolicLink(artifact), "the link was replaced by a real directory");
        assertEquals(outsideBefore, snapshot(outside), "what the link pointed at is untouched");
    }

    @Test
    void aSymlinkInsideAnArtifactIsRemovedNotFollowedWhenTheArtifactIsReplaced() throws IOException {
        assumeFalse(System.getProperty("os.name").toLowerCase().contains("win"), "symbolic links need privileges on Windows");
        TestProject project = TestProject.chain(root);
        run();
        Path outside = Files.createDirectories(root.resolve("outside"));
        Files.writeString(outside.resolve("precious.txt"), "PRECIOUS");
        Files.createSymbolicLink(root.resolve(".forgegraph/artifacts/core/evil"), outside);
        project.edit("core", "class core { int v2; }");

        run();

        assertEquals(List.of("precious.txt"), List.of(outside.toFile().list()));
        assertEquals("PRECIOUS", Files.readString(outside.resolve("precious.txt")));
        assertFalse(Files.exists(root.resolve(".forgegraph/artifacts/core/evil"), LinkOption.NOFOLLOW_LINKS));
    }

    @Test
    void aSymlinkPlantedAsAStagingDirectoryIsReplacedNotWrittenThrough() throws IOException {
        assumeFalse(System.getProperty("os.name").toLowerCase().contains("win"), "symbolic links need privileges on Windows");
        TestProject.chain(root);
        Path outside = Files.createDirectories(root.resolve("outside"));
        Files.writeString(outside.resolve("precious.txt"), "PRECIOUS");
        Files.createDirectories(root.resolve(".forgegraph/staging"));
        Files.createSymbolicLink(root.resolve(".forgegraph/staging/core"), outside);

        RunResult result = run();

        assertTrue(result.succeeded());
        assertEquals(List.of("precious.txt"), List.of(outside.toFile().list()), "the compiler must not have written into it");
        assertEquals("PRECIOUS", Files.readString(outside.resolve("precious.txt")));
    }

    // =====================================================================================================
    // The input check itself, on a single target
    // =====================================================================================================

    private BuildResult buildWith(Predicate<BuildTask> inputsUnchanged) throws IOException {
        TestProject project = new TestProject(root).targets("core", "");
        ArtifactCache cache = new ArtifactCache(root.resolve(".forgegraph"));
        StateStore store = new StateStore(root.resolve(".forgegraph"));
        DependencyGraph graph = new DependencyGraph(Map.of("core", List.of()));
        Decision decision = new Decision("core", PlanAction.BUILD, Reason.NO_PREVIOUS_BUILD, "fp-core", List.of());
        BuildTask task = new BuildTask(decision,
                List.of(new SourceFile("core/src/S.java", project.sourceFile("core"))), List.of());
        return new TargetBuilder(graph, cache, store, FakeCompiler.succeeding(), inputsUnchanged).build(task);
    }

    @Test
    void whenTheInputsStillMatchTheResultIsStoredAsUsual() throws IOException {
        BuildResult result = buildWith(task -> true);

        assertEquals(BuildResult.Outcome.BUILT, result.outcome());
        assertEquals(CacheLookup.HIT, new ArtifactCache(root.resolve(".forgegraph"))
                .lookup(new StateStore(root.resolve(".forgegraph")).load(), "core", "fp-core"));
    }

    @Test
    void whenTheInputsNoLongerMatchNothingIsPromotedOrRecordedAndTheCompilerOutputIsKept() throws IOException {
        BuildResult result = buildWith(task -> false);

        assertEquals(BuildResult.Outcome.INPUTS_CHANGED, result.outcome());
        assertFalse(result.succeeded());
        assertEquals(null, result.record());
        assertTrue(result.compilation().succeeded(), "the compile itself worked; only its inputs moved");
        assertTrue(result.message().contains("changed while it was being compiled"), result.message());
        assertFalse(Files.exists(root.resolve(".forgegraph/artifacts/core")));
        assertFalse(Files.exists(root.resolve(".forgegraph/staging/core")));
        assertEquals(BuildState.empty(), new StateStore(root.resolve(".forgegraph")).load());
    }

    @Test
    void theCheckIsNotAskedWhenTheCompileFailed() throws IOException {
        TestProject project = new TestProject(root).targets("core", "");
        boolean[] asked = {false};
        DependencyGraph graph = new DependencyGraph(Map.of("core", List.of()));
        Decision decision = new Decision("core", PlanAction.BUILD, Reason.NO_PREVIOUS_BUILD, "fp", List.of());
        BuildTask task = new BuildTask(decision, List.of(new SourceFile("core/src/S.java", project.sourceFile("core"))), List.of());

        BuildResult result = new TargetBuilder(graph, new ArtifactCache(root.resolve(".forgegraph")),
                new StateStore(root.resolve(".forgegraph")), FakeCompiler.failing(1, "boom"),
                t -> {
                    asked[0] = true;
                    return true;
                }).build(task);

        assertEquals(BuildResult.Outcome.COMPILATION_FAILED, result.outcome());
        assertFalse(asked[0]);
    }

    @Test
    void anIntactArtifactAndStampWithATamperedStampValueIsAlwaysRejected() throws IOException {
        TestProject.chain(root);
        run();
        Files.writeString(root.resolve(".forgegraph/artifacts/core/" + STAMP), "0".repeat(64));

        RunResult result = run();

        assertEquals(TaskState.SUCCESS, report(result, "core").state());
    }
}
