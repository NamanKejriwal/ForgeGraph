package com.forgegraph.cli;

import static com.forgegraph.compile.Javac.write;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.api.io.TempDir;

/**
 * Starts the real program, {@link Main}, in a separate JVM. This is the only place the process exit code and the
 * use of the current working directory can be checked, because {@code System.exit} cannot be called in a test.
 */
@Timeout(value = 180, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class MainProcessTest {

    @TempDir
    Path project;

    @TempDir
    Path scratch;

    record ProgramRun(int exitCode, String out, String err) {
    }

    /** Runs {@code Main} with {@code args} in {@code workingDirectory}, as {@code java -cp ... com.forgegraph.cli.Main}. */
    private ProgramRun main(Path workingDirectory, String... args) throws IOException, InterruptedException {
        List<String> command = new ArrayList<>(List.of(
                Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-cp", System.getProperty("java.class.path"),
                Main.class.getName()));
        command.addAll(List.of(args));

        Path out = Files.createTempFile(scratch, "out", ".txt");
        Path err = Files.createTempFile(scratch, "err", ".txt");
        Process process = new ProcessBuilder(command)
                .directory(workingDirectory.toFile())
                .redirectOutput(out.toFile())
                .redirectError(err.toFile())
                .start();
        assertTrue(process.waitFor(120, TimeUnit.SECONDS), "the program did not finish");
        return new ProgramRun(process.exitValue(), Files.readString(out), Files.readString(err));
    }

    // ---- exit codes that need no compiler ----

    @Test
    void noArgumentsIsAUsageErrorWithExitCode2() throws Exception {
        ProgramRun result = main(project);

        assertEquals(2, result.exitCode());
        assertEquals("", result.out());
        assertTrue(result.err().startsWith("Error: No command given\nUsage: forgegraph <command>"), result.err());
    }

    @Test
    void anUnknownCommandExitsWith2() throws Exception {
        assertEquals(2, main(project, "frobnicate").exitCode());
    }

    @Test
    void aMissingBuildJsonInTheCurrentDirectoryExitsWith2() throws Exception {
        ProgramRun result = main(project, "run");

        assertEquals(2, result.exitCode());
        assertTrue(result.err().startsWith("Error: Build configuration not found:"), result.err());
    }

    @Test
    void initCreatesBuildJsonInTheCurrentDirectoryAndExitsWith0() throws Exception {
        ProgramRun result = main(project, "init");

        assertEquals(0, result.exitCode(), result.err());
        assertTrue(Files.isRegularFile(project.resolve("build.json")), "the project is the working directory");
        assertEquals(2, main(project, "init").exitCode(), "a second init must refuse to overwrite");
    }

    @Test
    void statusAndCleanWorkWithNoCacheAndExitWith0() throws Exception {
        ProgramRun status = main(project, "status");
        ProgramRun clean = main(project, "clean");

        assertEquals(0, status.exitCode());
        assertTrue(status.out().startsWith("Cache directory: .forgegraph (not created yet)"), status.out());
        assertEquals(0, clean.exitCode());
        assertEquals("Nothing to clean: .forgegraph does not exist\n", clean.out());
    }

    @Test
    void aCycleExitsWith2AndPrintsTheExactPath() throws Exception {
        write(project.resolve("build.json"), """
                {"targets": [
                  {"name": "a", "sourceDirs": ["a"], "dependencies": ["b"]},
                  {"name": "b", "sourceDirs": ["b"], "dependencies": ["a"]}]}""");

        ProgramRun result = main(project, "affected", "a");

        assertEquals(2, result.exitCode());
        assertEquals("Error: Cyclic dependency detected: a -> b -> a\n", result.err());
    }

    @Test
    void affectedNeedsNoCompilerAndPrintsTheDownstreamTargets() throws Exception {
        write(project.resolve("build.json"), """
                {"targets": [
                  {"name": "core", "sourceDirs": ["core"]},
                  {"name": "app", "sourceDirs": ["app"], "dependencies": ["core"]}]}""");

        ProgramRun result = main(project, "affected", "core");

        assertEquals(0, result.exitCode(), result.err());
        assertEquals("Targets affected by 'core':\n  app\n", result.out());
    }

    // ---- the whole program with the real javac ----

    @Test
    @EnabledIf("com.forgegraph.compile.Javac#isAvailable")
    void aFullSessionInTheCurrentDirectoryWithTheRealCompiler() throws Exception {
        assertEquals(0, main(project, "init").exitCode());
        write(project.resolve("src/app/App.java"), "package app; public class App { public int one() { return 1; } }");

        ProgramRun first = main(project, "run");
        assertEquals(0, first.exitCode(), first.out() + first.err());
        assertEquals("REBUILT  app  no previous build\n\nSummary: 1 rebuilt, 0 skipped, 0 failed, 0 blocked\n", first.out());

        ProgramRun second = main(project, "run");
        assertEquals(0, second.exitCode());
        assertEquals("SKIPPED  app  fingerprint unchanged (cache hit)\n\nSummary: 0 rebuilt, 1 skipped, 0 failed, 0 blocked\n", second.out());

        ProgramRun status = main(project, "status");
        assertEquals(0, status.exitCode());
        assertTrue(status.out().contains("Recorded targets: 1"), status.out());

        assertEquals(0, main(project, "explain", "app").exitCode());
        assertEquals(0, main(project, "clean").exitCode());
        assertFalse(Files.exists(project.resolve(".forgegraph")));
    }

    @Test
    @EnabledIf("com.forgegraph.compile.Javac#isAvailable")
    void aCompileErrorMakesTheProgramExitWith1() throws Exception {
        main(project, "init");
        write(project.resolve("src/app/App.java"), "package app; public class App { int x = \"not an int\"; }");

        ProgramRun result = main(project, "run");

        assertEquals(1, result.exitCode());
        assertTrue(result.out().startsWith("FAILED   app  compilation failed (javac exit code 1)\n"), result.out());
        assertTrue(result.out().contains("    src/app/App.java:1: error: incompatible types"), result.out());
        assertEquals("", result.err(), "a build failure is reported on standard output as part of the report");
    }

    @Test
    @EnabledIf("com.forgegraph.compile.Javac#isAvailable")
    void theWorkingDirectoryDecidesTheProject() throws Exception {
        Path other = Files.createDirectories(scratch.resolve("other"));
        main(project, "init");
        write(project.resolve("src/app/App.java"), "package app; public class App {}");

        assertEquals(0, main(project, "run").exitCode());
        ProgramRun elsewhere = main(other, "run");

        assertEquals(2, elsewhere.exitCode(), "no build.json in the other directory, so it is not a project");
        assertFalse(Files.exists(other.resolve(".forgegraph")));
    }
}
