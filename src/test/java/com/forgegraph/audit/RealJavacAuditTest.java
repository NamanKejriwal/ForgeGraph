package com.forgegraph.audit;

import static com.forgegraph.compile.Javac.write;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.forgegraph.cli.Cli;
import com.forgegraph.cli.Main;
import com.forgegraph.engine.BuildEngine;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.api.io.TempDir;

/**
 * The real compiler in separate JVMs and in awkward places. Running the program several times in fresh JVMs is the
 * only way to catch output that depends on hash-map iteration order or other per-process state, because such orders
 * change from one JVM to the next but not within one.
 */
@EnabledIf("com.forgegraph.compile.Javac#isAvailable")
@Timeout(value = 300, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class RealJavacAuditTest {

    private static final String CORE = "package core; public class Core { public String name() { return \"core\"; } }";
    private static final String MODEL = "package model; import core.Core; public class Model { public Core core() { return new Core(); } }";
    private static final String SERVICE = "package service; import model.Model; public class Service { public String run() { return new Model().core().name(); } }";
    private static final String BROKEN = "package model; public class Model { int x = \"not an int\"; }";

    @TempDir
    Path base;

    record Program(int exitCode, String out, String err) {
    }

    private static Program main(Path workingDirectory, String... args) throws IOException, InterruptedException {
        List<String> command = new ArrayList<>(List.of(
                Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-cp", System.getProperty("java.class.path"), Main.class.getName()));
        command.addAll(List.of(args));
        Path out = Files.createTempFile(workingDirectory.getParent(), "out", ".txt");
        Path err = Files.createTempFile(workingDirectory.getParent(), "err", ".txt");
        Process process = new ProcessBuilder(command).directory(workingDirectory.toFile())
                .redirectOutput(out.toFile()).redirectError(err.toFile()).start();
        assertTrue(process.waitFor(180, TimeUnit.SECONDS), "the program did not finish");
        return new Program(process.exitValue(), Files.readString(out), Files.readString(err));
    }

    private static void project(Path dir) throws IOException {
        write(dir.resolve("build.json"), """
                {"targets": [
                  {"name": "core",    "sourceDirs": ["core/src"],    "compilerFlags": ["--release", "17"]},
                  {"name": "model",   "sourceDirs": ["model/src"],   "dependencies": ["core"],  "compilerFlags": ["--release", "17"]},
                  {"name": "service", "sourceDirs": ["service/src"], "dependencies": ["model"], "compilerFlags": ["--release", "17"]},
                  {"name": "extra",   "sourceDirs": ["extra/src"],   "compilerFlags": ["--release", "17"]}]}""");
        write(dir.resolve("core/src/core/Core.java"), CORE);
        write(dir.resolve("model/src/model/Model.java"), MODEL);
        write(dir.resolve("service/src/service/Service.java"), SERVICE);
        write(dir.resolve("extra/src/extra/Extra.java"), "package extra; public class Extra {}");
    }

    private static Map<String, String> snapshot(Path dir) throws IOException {
        Map<String, String> files = new TreeMap<>();
        if (!Files.isDirectory(dir)) {
            return files;
        }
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

    // =====================================================================================================
    // Determinism across JVMs and across directories
    // =====================================================================================================

    @Test
    void identicalProjectsInDifferentDirectoriesGiveIdenticalOutputAndByteIdenticalCachesFromSeparateJvms() throws Exception {
        Path a = Files.createDirectories(base.resolve("first/project one"));
        Path b = Files.createDirectories(base.resolve("second/another place"));
        project(a);
        project(b);

        Program firstA = main(a, "run");
        Program firstB = main(b, "run");
        Program againA = main(a, "run");
        Program againB = main(b, "run");

        assertEquals(0, firstA.exitCode(), firstA.out() + firstA.err());
        assertEquals(firstA, firstB, "two JVMs, two directories, same project: identical");
        assertEquals(againA, againB);
        assertTrue(againA.out().startsWith("SKIPPED  core"), againA.out());
        assertEquals(snapshot(a.resolve(".forgegraph")), snapshot(b.resolve(".forgegraph")),
                "artifacts and state.json must not depend on where the project lives or on the JVM that built it");
        for (String command : List.of("status", "affected core", "explain service")) {
            String[] args = command.split(" ");
            assertEquals(main(a, args), main(b, args), command);
        }
    }

    @Test
    void aFailingBuildPrintsTheSameReportFromEveryJvmAndEveryDirectory() throws Exception {
        Path a = Files.createDirectories(base.resolve("first/project"));
        Path b = Files.createDirectories(base.resolve("second/elsewhere"));
        project(a);
        project(b);
        assertEquals(0, main(a, "run").exitCode());
        assertEquals(0, main(b, "run").exitCode());
        write(a.resolve("model/src/model/Model.java"), BROKEN);
        write(b.resolve("model/src/model/Model.java"), BROKEN);

        Program one = main(a, "run");
        Program two = main(b, "run");
        Program three = main(a, "run");

        assertEquals(1, one.exitCode());
        assertEquals(one, two, "the diagnostics are relative to the project, so the directory cannot show");
        assertEquals(one, three, "and a fresh JVM cannot change the order of anything");
        assertEquals("", one.err());
        assertFalse(one.out().contains(a.toString()) || one.out().contains(b.toString()), "no absolute path in the report");
        assertTrue(one.out().contains("BLOCKED  service"), one.out());
        assertTrue(one.out().contains("SKIPPED  extra"), "the independent branch is unaffected: " + one.out());
    }

    // =====================================================================================================
    // Awkward places and inputs, with the real compiler
    // =====================================================================================================

    private static Program inProcess(Path project, String... args) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int code = new Cli(BuildEngine.forProject(project), new PrintStream(out, true, StandardCharsets.UTF_8),
                new PrintStream(err, true, StandardCharsets.UTF_8)).run(args);
        return new Program(code, out.toString(StandardCharsets.UTF_8), err.toString(StandardCharsets.UTF_8));
    }

    @Test
    void aProjectInADirectoryWithSpacesUnicodeAndQuotesBuildsAndReportsProjectRelativePaths() throws IOException {
        Path dir = Files.createDirectories(base.resolve("my prøject é \"quoted\""));
        write(dir.resolve("build.json"), "{\"targets\": [{\"name\": \"app\", \"sourceDirs\": [\"src\"]}]}");
        write(dir.resolve("src/p/A.java"), "package p; public class A { int x = \"not an int\"; }");

        Program broken = inProcess(dir, "run");
        write(dir.resolve("src/p/A.java"), "package p; public class A {}");
        Program fixed = inProcess(dir, "run");

        assertEquals(1, broken.exitCode());
        assertTrue(broken.out().contains("    src/p/A.java:1: error: incompatible types"), broken.out());
        assertFalse(broken.out().contains("prøject"), "the odd directory name must not appear in the diagnostics");
        assertEquals(0, fixed.exitCode(), fixed.out());
        assertTrue(fixed.out().startsWith("REBUILT  app  no previous build"), fixed.out());
    }

    @Test
    void aFileWhoseNameHasSpacesAndUnicodeCompilesAndIsPartOfTheFingerprint() throws IOException {
        Path dir = Files.createDirectories(base.resolve("names"));
        write(dir.resolve("build.json"), "{\"targets\": [{\"name\": \"app\", \"sourceDirs\": [\"src dir\"]}]}");
        write(dir.resolve("src dir/p/A.java"), "package p; public class A {}");
        write(dir.resolve("src dir/p/Ünïcode.java"), "package p; public class Ünïcode {}");

        Program first = inProcess(dir, "run");
        Program second = inProcess(dir, "run");
        write(dir.resolve("src dir/p/Ünïcode.java"), "package p; public class Ünïcode { int x; }");
        Program third = inProcess(dir, "run");

        assertEquals(0, first.exitCode(), first.out());
        assertTrue(second.out().startsWith("SKIPPED  app"), second.out());
        assertTrue(third.out().startsWith("REBUILT  app  source fingerprint changed"), third.out());
    }

    @Test
    void aBadCompilerFlagIsABuildFailureShownInJavacsWordsAndOnlyThatTargetFails() throws IOException {
        Path dir = Files.createDirectories(base.resolve("flags"));
        write(dir.resolve("build.json"), """
                {"targets": [
                  {"name": "bad",  "sourceDirs": ["src"], "compilerFlags": ["--no-such-flag"]},
                  {"name": "good", "sourceDirs": ["src"]},
                  {"name": "after", "sourceDirs": ["other"], "dependencies": ["bad"]}]}""");
        write(dir.resolve("src/A.java"), "class A {}");
        write(dir.resolve("other/B.java"), "class B {}");

        Program result = inProcess(dir, "run");

        assertEquals(1, result.exitCode());
        assertTrue(result.out().contains("FAILED   bad    compilation failed (javac exit code 2)"), result.out());
        assertTrue(result.out().contains("invalid flag: --no-such-flag"), result.out());
        assertTrue(result.out().contains("REBUILT  good"), result.out());
        assertTrue(result.out().contains("BLOCKED  after  dependency [bad] failed to compile"), result.out());
    }

    @Test
    void aTargetWhoseSourcesAreDeletedAfterABuildIsAPlanningErrorNotAStaleSkip() throws IOException {
        Path dir = Files.createDirectories(base.resolve("deleted"));
        project(dir);
        assertEquals(0, inProcess(dir, "run").exitCode());
        Files.delete(dir.resolve("extra/src/extra/Extra.java"));

        Program result = inProcess(dir, "run");

        assertEquals(Cli.EXIT_INVALID, result.exitCode(), "an empty target must not be quietly skipped from the cache");
        assertTrue(result.err().contains("extra: no .java files found in [extra/src]"), result.err());
    }
}
