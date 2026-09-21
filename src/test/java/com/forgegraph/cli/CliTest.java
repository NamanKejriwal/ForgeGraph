package com.forgegraph.cli;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeFalse;

import com.forgegraph.compile.TargetCompiler;
import com.forgegraph.engine.BuildEngine;
import com.forgegraph.engine.FakeCompiler;
import com.forgegraph.engine.TestProject;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * The command line with a fake compiler: the exact text every command prints, and every exit code.
 * The same commands with the real javac are in {@link CliEndToEndTest}.
 */
@Timeout(value = 60, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class CliTest {

    @TempDir
    Path root;

    /** What one invocation printed and returned. */
    record Outcome(int code, String out, String err) {
    }

    private Outcome cli(TargetCompiler compiler, int concurrency, Path project, String... args) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int code = new Cli(
                        new BuildEngine(project, compiler, concurrency),
                        new PrintStream(out, true, StandardCharsets.UTF_8),
                        new PrintStream(err, true, StandardCharsets.UTF_8))
                .run(args);
        return new Outcome(code, out.toString(StandardCharsets.UTF_8), err.toString(StandardCharsets.UTF_8));
    }

    private Outcome cli(String... args) {
        return cli(FakeCompiler.succeeding(), 4, root, args);
    }

    private Outcome cli(TargetCompiler compiler, String... args) {
        return cli(compiler, 4, root, args);
    }

    // ---- run: the report ----

    @Test
    void aBuildFromScratchReportsEveryTargetAsRebuiltWithNoPreviousBuild() {
        TestProject.chain(root);

        Outcome result = cli("run");

        assertEquals(Cli.EXIT_OK, result.code());
        assertEquals("""
                REBUILT  core     no previous build
                REBUILT  model    no previous build
                REBUILT  service  no previous build
                REBUILT  cli      no previous build

                Summary: 4 rebuilt, 0 skipped, 0 failed, 0 blocked
                """, result.out());
        assertEquals("", result.err());
    }

    @Test
    void anUnchangedSecondBuildReportsCacheHits() {
        TestProject.chain(root);
        cli("run");

        Outcome result = cli("run");

        assertEquals(Cli.EXIT_OK, result.code());
        assertEquals("""
                SKIPPED  core     fingerprint unchanged (cache hit)
                SKIPPED  model    fingerprint unchanged (cache hit)
                SKIPPED  service  fingerprint unchanged (cache hit)
                SKIPPED  cli      fingerprint unchanged (cache hit)

                Summary: 0 rebuilt, 4 skipped, 0 failed, 0 blocked
                """, result.out());
    }

    @Test
    void aSourceChangeIsExplainedAsAChangeAtTheOriginAndRebuildsAtEachDependent() {
        TestProject project = TestProject.chain(root);
        cli("run");
        project.edit("model", "class model { int changed; }");

        Outcome result = cli("run");

        assertEquals(Cli.EXIT_OK, result.code());
        assertEquals("""
                SKIPPED  core     fingerprint unchanged (cache hit)
                REBUILT  model    source fingerprint changed (sources or compiler flags)
                REBUILT  service  dependency [model] was rebuilt
                REBUILT  cli      dependency [service] was rebuilt

                Summary: 3 rebuilt, 1 skipped, 0 failed, 0 blocked
                """, result.out());
    }

    @Test
    void aMissingArtifactIsExplainedAsSuch() throws IOException {
        TestProject.chain(root);
        cli("run");
        try (Stream<Path> walk = Files.walk(root.resolve(".forgegraph/artifacts/service"))) {
            for (Path path : (Iterable<Path>) walk.sorted(Comparator.reverseOrder())::iterator) {
                Files.delete(path);
            }
        }

        Outcome result = cli("run");

        assertEquals("""
                SKIPPED  core     fingerprint unchanged (cache hit)
                SKIPPED  model    fingerprint unchanged (cache hit)
                REBUILT  service  cached artifact missing or invalid
                REBUILT  cli      dependency [service] was rebuilt

                Summary: 2 rebuilt, 2 skipped, 0 failed, 0 blocked
                """, result.out());
    }

    @Test
    void aDiamondRebuildsBothBranchesAndNamesBothAsTheJoinsCauses() {
        TestProject project = TestProject.diamond(root);
        cli("run");
        project.edit("base", "class base { int x; }");

        Outcome result = cli("run");

        assertEquals("""
                REBUILT  base   source fingerprint changed (sources or compiler flags)
                REBUILT  left   dependency [base] was rebuilt
                REBUILT  right  dependency [base] was rebuilt
                REBUILT  top    dependencies [left, right] were rebuilt

                Summary: 4 rebuilt, 0 skipped, 0 failed, 0 blocked
                """, result.out());
    }

    @Test
    void disconnectedTargetsAreReportedIndependently() {
        TestProject project = TestProject.disconnected(root);
        cli("run");
        project.edit("b", "class b { int x; }");

        Outcome result = cli("run");

        assertEquals("""
                SKIPPED  a  fingerprint unchanged (cache hit)
                REBUILT  b  source fingerprint changed (sources or compiler flags)
                SKIPPED  c  fingerprint unchanged (cache hit)

                Summary: 1 rebuilt, 2 skipped, 0 failed, 0 blocked
                """, result.out());
    }

    // ---- run: failures ----

    @Test
    void aCompilationFailureShowsTheCompilersOutputAndBlocksTheDependents() {
        TestProject.chain(root);

        Outcome result = cli(FakeCompiler.failingFor("model"), "run");

        assertEquals(Cli.EXIT_BUILD_FAILED, result.code());
        assertEquals("""
                REBUILT  core     no previous build
                FAILED   model    compilation failed (javac exit code 1)
                    model/src/S0.java:1: error: simulated failure
                    1 error
                BLOCKED  service  dependency [model] failed to compile
                BLOCKED  cli      dependency [service] did not build (root cause: [model] failed to compile)

                Summary: 1 rebuilt, 0 skipped, 1 failed, 2 blocked
                """, result.out());
        assertEquals("", result.err(), "a build failure is part of the report, not an error message");
    }

    @Test
    void aFailureInADiamondBranchBlocksTheJoinAndNamesTheRootCause() {
        TestProject.diamond(root);

        Outcome result = cli(FakeCompiler.failingFor("left"), "run");

        assertEquals(Cli.EXIT_BUILD_FAILED, result.code());
        assertTrue(result.out().contains("BLOCKED  top    dependency [left] failed to compile"), result.out());
        // A first build: every target has no previous build, which is reported ahead of "dependency rebuilt".
        assertTrue(result.out().contains("REBUILT  right  no previous build"), result.out());
    }

    @Test
    void afterFixingTheFailureTheNextRunRecoversAndExitsZero() {
        TestProject.chain(root);
        assertEquals(Cli.EXIT_BUILD_FAILED, cli(FakeCompiler.failingFor("model"), "run").code());

        Outcome recovered = cli("run");

        assertEquals(Cli.EXIT_OK, recovered.code());
        assertEquals("""
                SKIPPED  core     fingerprint unchanged (cache hit)
                REBUILT  model    no previous build
                REBUILT  service  no previous build
                REBUILT  cli      no previous build

                Summary: 3 rebuilt, 1 skipped, 0 failed, 0 blocked
                """, recovered.out());
    }

    // ---- affected ----

    @Test
    void affectedListsTheDownstreamTargets() {
        TestProject.chain(root);

        Outcome result = cli("affected", "model");

        assertEquals(Cli.EXIT_OK, result.code());
        assertEquals("""
                Targets affected by 'model':
                  cli
                  service
                """, result.out());
    }

    @Test
    void affectedSaysSoWhenNothingDependsOnTheTarget() {
        TestProject.chain(root);

        assertEquals("No targets depend on 'cli'\n", cli("affected", "cli").out());
    }

    @Test
    void affectedOfADiamondsBaseListsEveryTargetOnce() {
        TestProject.diamond(root);

        assertEquals("""
                Targets affected by 'base':
                  left
                  right
                  top
                """, cli("affected", "base").out());
    }

    @Test
    void affectedForAnUnknownTargetIsAnInvalidRequest() {
        TestProject.chain(root);

        Outcome result = cli("affected", "nope");

        assertEquals(Cli.EXIT_INVALID, result.code());
        assertEquals("", result.out());
        assertEquals("Error: Unknown target 'nope'. Defined targets: cli, core, model, service\n", result.err());
    }

    // ---- explain ----

    @Test
    void explainAnUnchangedTarget() {
        TestProject.chain(root);
        cli("run");

        assertEquals("""
                Target:   core
                Decision: SKIP
                Reason:   fingerprint unchanged (cache hit)
                """, cli("explain", "core").out());
    }

    @Test
    void explainATargetThatNeverBuilt() {
        TestProject.chain(root);

        assertEquals("""
                Target:   model
                Decision: REBUILD
                Reason:   no previous build
                """, cli("explain", "model").out());
    }

    @Test
    void explainTracesADependentBackToTheChange() {
        TestProject project = TestProject.chain(root);
        cli("run");
        project.edit("model", "class model { int changed; }");

        Outcome result = cli("explain", "cli");

        assertEquals(Cli.EXIT_OK, result.code());
        assertEquals("""
                Target:   cli
                Decision: REBUILD
                Reason:   dependency [service] will be rebuilt
                Trace:
                  cli: dependency [service] will be rebuilt
                  service: dependency [model] will be rebuilt
                  model: source fingerprint changed (sources or compiler flags)
                """, result.out());
    }

    @Test
    void explainDoesNotBuildAnythingOrTouchTheCache() throws IOException {
        TestProject project = TestProject.chain(root);
        FakeCompiler compiler = FakeCompiler.succeeding();

        cli(compiler, "explain", "service");

        assertEquals(List.of(), compiler.requests());
        assertFalse(Files.exists(project.cacheDir()));
    }

    @Test
    void explainForAnUnknownTargetIsAnInvalidRequest() {
        TestProject.chain(root);

        Outcome result = cli("explain", "nope");

        assertEquals(Cli.EXIT_INVALID, result.code());
        assertTrue(result.err().startsWith("Error: Unknown target 'nope'"), result.err());
    }

    // ---- status, clean, init ----

    @Test
    void statusBeforeAnyBuild() {
        TestProject.chain(root);

        assertEquals("""
                Cache directory: .forgegraph (not created yet)
                Cache size: 0 bytes in 0 files
                Recorded targets: 0
                """, cli("status").out());
    }

    @Test
    void statusAfterABuildListsTheRecordedTargets() {
        TestProject.chain(root);
        cli("run");

        Outcome result = cli("status");

        assertEquals(Cli.EXIT_OK, result.code());
        List<String> lines = result.out().lines().toList();
        assertEquals("Cache directory: .forgegraph", lines.get(0));
        assertTrue(Pattern.matches("Cache size: \\d+ bytes in 9 files", lines.get(1)), lines.get(1));
        assertEquals("Recorded targets: 4", lines.get(2));
        assertTrue(Pattern.matches("  cli      SUCCESS  artifact ok  fingerprint [0-9a-f]{12}", lines.get(3)), lines.get(3));
        assertTrue(Pattern.matches("  core     SUCCESS  artifact ok  fingerprint [0-9a-f]{12}", lines.get(4)), lines.get(4));
        assertEquals(7, lines.size());
    }

    @Test
    void statusFlagsAMissingArtifact() throws IOException {
        TestProject.chain(root);
        cli("run");
        try (Stream<Path> walk = Files.walk(root.resolve(".forgegraph/artifacts/model"))) {
            for (Path path : (Iterable<Path>) walk.sorted(Comparator.reverseOrder())::iterator) {
                Files.delete(path);
            }
        }

        String out = cli("status").out();

        assertTrue(Pattern.compile("  model    SUCCESS  artifact MISSING  fingerprint").matcher(out).find(), out);
        assertTrue(out.contains("  core     SUCCESS  artifact ok"), out);
    }

    @Test
    void statusDoesNotNeedAValidBuildJson() {
        // status reads the cache, not the configuration.
        Outcome result = cli("status");

        assertEquals(Cli.EXIT_OK, result.code());
        assertTrue(result.out().startsWith("Cache directory: .forgegraph (not created yet)"), result.out());
    }

    @Test
    void cleanRemovesTheCacheAndReportsHowMuch() {
        TestProject project = TestProject.chain(root);
        cli("run");

        Outcome result = cli("clean");

        assertEquals(Cli.EXIT_OK, result.code());
        assertEquals("Removed .forgegraph (9 files)\n", result.out());
        assertFalse(Files.exists(project.cacheDir()));
        assertTrue(Files.exists(root.resolve("build.json")));
    }

    @Test
    void cleanWithNothingToCleanSaysSoAndSucceeds() {
        TestProject.chain(root);

        Outcome result = cli("clean");

        assertEquals(Cli.EXIT_OK, result.code());
        assertEquals("Nothing to clean: .forgegraph does not exist\n", result.out());
    }

    @Test
    void afterCleanTheNextRunRebuildsEverything() {
        TestProject.chain(root);
        cli("run");
        cli("clean");

        Outcome result = cli("run");

        assertTrue(result.out().contains("REBUILT  core     no previous build"), result.out());
        assertTrue(result.out().endsWith("Summary: 4 rebuilt, 0 skipped, 0 failed, 0 blocked\n"), result.out());
    }

    @Test
    void initCreatesAScaffoldWhichThenBuildsOnceSourcesExist() throws IOException {
        Outcome init = cli("init");

        assertEquals(Cli.EXIT_OK, init.code());
        assertEquals("Created build.json. Put your Java sources under src/ and run 'build run'.\n", init.out());
        assertTrue(Files.isRegularFile(root.resolve("build.json")));

        Files.createDirectories(root.resolve("src"));
        Files.writeString(root.resolve("src/App.java"), "class App {}");
        Outcome run = cli("run");
        assertEquals(Cli.EXIT_OK, run.code());
        assertTrue(run.out().startsWith("REBUILT  app  no previous build"), run.out());
    }

    @Test
    void initRefusesToOverwriteAnExistingBuildJson() throws IOException {
        Files.writeString(root.resolve("build.json"), "precious");

        Outcome result = cli("init");

        assertEquals(Cli.EXIT_INVALID, result.code());
        assertEquals("Error: build.json already exists; refusing to overwrite it\n", result.err());
        assertEquals("precious", Files.readString(root.resolve("build.json")));
    }

    // ---- invalid command lines ----

    static Stream<Arguments> badCommandLines() {
        return Stream.of(
                Arguments.of(new String[] {}, "No command given"),
                Arguments.of(new String[] {"bogus"}, "Unknown command 'bogus'"),
                Arguments.of(new String[] {"--help"}, "Unknown command '--help'"),
                Arguments.of(new String[] {"RUN"}, "Unknown command 'RUN'"),
                Arguments.of(new String[] {"run", "extra"}, "'run' takes no arguments, but got 'extra'"),
                Arguments.of(new String[] {"init", "--force"}, "'init' takes no arguments, but got '--force'"),
                Arguments.of(new String[] {"clean", "all"}, "'clean' takes no arguments, but got 'all'"),
                Arguments.of(new String[] {"status", "-v"}, "'status' takes no arguments, but got '-v'"),
                Arguments.of(new String[] {"explain"}, "'explain' needs a target name"),
                Arguments.of(new String[] {"affected"}, "'affected' needs a target name"),
                Arguments.of(new String[] {"explain", "a", "b"}, "'explain' takes one target, but got extra argument 'b'"),
                Arguments.of(new String[] {"affected", "a", "b"}, "'affected' takes one target, but got extra argument 'b'"));
    }

    @ParameterizedTest(name = "{1}")
    @MethodSource("badCommandLines")
    void aBadCommandLineIsAUsageErrorWithTheUsageText(String[] args, String expectedMessage) {
        TestProject.chain(root);

        Outcome result = cli(args);

        assertEquals(Cli.EXIT_INVALID, result.code());
        assertEquals("", result.out(), "nothing goes to standard output");
        assertTrue(result.err().startsWith("Error: " + expectedMessage + "\nUsage: build <command>"), result.err());
        assertTrue(result.err().contains("  explain <target>    Explain why a target would be rebuilt or skipped"), result.err());
    }

    @Test
    void aBadCommandLineDoesNothing() {
        TestProject.chain(root);
        FakeCompiler compiler = FakeCompiler.succeeding();

        cli(compiler, "run", "extra");

        assertEquals(List.of(), compiler.requests());
        assertFalse(Files.exists(root.resolve(".forgegraph")));
    }

    // ---- invalid projects ----

    @Test
    void aMissingBuildJsonIsAnInvalidConfiguration() {
        Outcome result = cli("run");

        assertEquals(Cli.EXIT_INVALID, result.code());
        assertEquals("", result.out());
        assertTrue(result.err().startsWith("Error: Build configuration not found:"), result.err());
    }

    @Test
    void invalidJsonIsAnInvalidConfiguration() {
        new TestProject(root).config("{ this is not json");

        Outcome result = cli("run");

        assertEquals(Cli.EXIT_INVALID, result.code());
        assertTrue(result.err().startsWith("Error: Invalid JSON:"), result.err());
    }

    @Test
    void anUnknownDependencyIsReportedAsAnUnknownTarget() {
        new TestProject(root).config("""
                {"targets": [{"name": "a", "sourceDirs": ["a/src"], "dependencies": ["ghost"]}]}""");

        Outcome result = cli("run");

        assertEquals(Cli.EXIT_INVALID, result.code());
        assertEquals("Error: Unknown target 'ghost' (declared as a dependency of 'a')\n", result.err());
    }

    @Test
    void aCycleIsReportedWithItsExactPathAndNothingIsBuilt() {
        new TestProject(root).targets("a", "c", "b", "a", "c", "b");
        FakeCompiler compiler = FakeCompiler.succeeding();

        Outcome result = cli(compiler, "run");

        assertEquals(Cli.EXIT_INVALID, result.code());
        assertEquals("Error: Cyclic dependency detected: a -> c -> b -> a\n", result.err());
        assertEquals("", result.out());
        assertEquals(List.of(), compiler.requests());
    }

    @Test
    void missingSourceDirectoriesAreReportedPerTargetAndNothingIsBuilt() {
        new TestProject(root).config("""
                {"targets": [{"name": "app", "sourceDirs": ["src"]}, {"name": "lib", "sourceDirs": ["lib/src"]}]}""");
        FakeCompiler compiler = FakeCompiler.succeeding();

        Outcome result = cli(compiler, "run");

        assertEquals(Cli.EXIT_INVALID, result.code());
        assertEquals("""
                Error: Cannot plan the build:
                  app: Invalid source directories: src (does not exist)
                  lib: Invalid source directories: lib/src (does not exist)
                """, result.err());
        assertEquals(List.of(), compiler.requests());
        assertFalse(Files.exists(root.resolve(".forgegraph")));
    }

    @Test
    void everyCommandThatReadsTheConfigurationRejectsAnInvalidOne() {
        new TestProject(root).config("[]");

        for (String[] args : List.of(
                new String[] {"run"}, new String[] {"explain", "a"}, new String[] {"affected", "a"})) {
            assertEquals(Cli.EXIT_INVALID, cli(args).code(), String.join(" ", args));
        }
    }

    // ---- other failures ----

    @Test
    void anUnreadableSourceFileIsAnUnexpectedErrorNotABuildFailure() throws IOException {
        TestProject project = TestProject.chain(root);
        Path file = project.sourceFile("core");
        Files.setPosixFilePermissions(file, Set.of());
        assumeFalse(Files.isReadable(file), "running with privileges that ignore file permissions");

        Outcome result = cli("run");

        assertEquals(Cli.EXIT_UNEXPECTED, result.code());
        assertEquals("", result.out());
        assertTrue(result.err().startsWith("Error: I/O error: Cannot read source file"), result.err());
    }

    @Test
    void anUnwritableProjectDirectoryIsAnUnexpectedErrorForInit() {
        assumeFalse(System.getProperty("os.name").toLowerCase().contains("win"), "directory permissions differ on Windows");
        root.toFile().setWritable(false);
        try {
            assumeFalse(Files.isWritable(root), "running with privileges that ignore file permissions");

            Outcome result = cli("init");

            assertEquals(Cli.EXIT_UNEXPECTED, result.code());
            assertTrue(result.err().startsWith("Error: I/O error:"), result.err());
        } finally {
            root.toFile().setWritable(true);
        }
    }

    @Test
    void interruptingABuildExitsWith130AndSaysSo() throws InterruptedException {
        TestProject.chain(root);
        CountDownLatch compiling = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        FakeCompiler blocking = FakeCompiler.succeedingAfter(target -> {
            compiling.countDown();
            try {
                release.await(20, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        AtomicInteger code = new AtomicInteger(-1);
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        Thread caller = new Thread(() -> code.set(new Cli(
                new BuildEngine(root, blocking, 2),
                new PrintStream(new ByteArrayOutputStream()),
                new PrintStream(err, true, StandardCharsets.UTF_8)).run("run")));

        caller.start();
        assertTrue(compiling.await(20, TimeUnit.SECONDS));
        caller.interrupt();
        caller.join(TimeUnit.SECONDS.toMillis(20));
        release.countDown();

        assertFalse(caller.isAlive());
        assertEquals(Cli.EXIT_INTERRUPTED, code.get());
        assertEquals("Error: Build interrupted\n", err.toString(StandardCharsets.UTF_8));
    }

    // ---- exit codes at a glance ----

    @Test
    void theExitCodesAreDistinctAndSensible() {
        assertEquals(0, Cli.EXIT_OK);
        assertEquals(1, Cli.EXIT_BUILD_FAILED);
        assertEquals(2, Cli.EXIT_INVALID);
        assertEquals(3, Cli.EXIT_UNEXPECTED);
        assertEquals(130, Cli.EXIT_INTERRUPTED);
        assertEquals(5, Set.of(Cli.EXIT_OK, Cli.EXIT_BUILD_FAILED, Cli.EXIT_INVALID, Cli.EXIT_UNEXPECTED, Cli.EXIT_INTERRUPTED).size());
    }

    // ---- determinism ----

    @Test
    void repeatingACommandOnAnUnchangedProjectPrintsTheSameText() {
        TestProject.diamond(root);
        cli("run");

        Outcome first = cli("run");
        for (int i = 0; i < 8; i++) {
            assertEquals(first, cli("run"), "run " + i);
        }
        assertEquals(cli("status"), cli("status"));
        assertEquals(cli("explain", "top"), cli("explain", "top"));
        assertEquals(cli("affected", "base"), cli("affected", "base"));
    }

    @Test
    void theSameProjectInTwoDirectoriesPrintsTheSameText(@TempDir Path other) {
        TestProject.diamond(root);
        TestProject.diamond(other);

        assertEquals(cli(FakeCompiler.failingFor("left"), 4, root, "run"), cli(FakeCompiler.failingFor("left"), 4, other, "run"));
        assertEquals(cli(FakeCompiler.succeeding(), 4, root, "run"), cli(FakeCompiler.succeeding(), 4, other, "run"));
    }

    @Test
    void theAmountOfConcurrencyDoesNotChangeWhatIsPrinted(@TempDir Path other) {
        TestProject.diamond(root);
        TestProject.diamond(other);

        Outcome sequential = cli(FakeCompiler.failingFor("base"), 1, root, "run");
        Outcome parallel = cli(FakeCompiler.failingFor("base"), 8, other, "run");

        assertEquals(sequential, parallel);
        assertEquals(Cli.EXIT_BUILD_FAILED, sequential.code());
    }

    @Test
    void aRunNeverThrowsWhateverGoesWrong() {
        // The contract of Cli.run is an exit code, never an exception, so the process always exits cleanly.
        new TestProject(root).config("{ broken");
        for (String[] args : List.of(
                new String[] {"run"}, new String[] {"status"}, new String[] {"clean"}, new String[] {"explain", "x"},
                new String[] {"affected", "x"}, new String[] {"init"}, new String[] {})) {
            int code = cli(args).code();
            assertTrue(code == Cli.EXIT_OK || code == Cli.EXIT_INVALID, String.join(" ", args) + " gave " + code);
        }
    }
}
