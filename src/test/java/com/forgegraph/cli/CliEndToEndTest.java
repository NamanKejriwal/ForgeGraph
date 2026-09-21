package com.forgegraph.cli;

import static com.forgegraph.compile.Javac.majorVersion;
import static com.forgegraph.compile.Javac.write;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.forgegraph.engine.BuildEngine;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.api.io.TempDir;

/**
 * The command line on real Java projects with the real {@code javac}: nothing is faked, so this is what a user
 * gets. Every scenario starts from an empty directory.
 *
 * <p>The chain project is {@code cli -> service -> model -> core}, where {@code Service} calls a method on the
 * {@code Core} object it gets from {@code Model}, so compiling it needs {@code core} on the classpath even
 * though it does not depend on {@code core} directly. The diamond project is {@code top -> {left, right} -> base}.
 */
@EnabledIf("com.forgegraph.compile.Javac#isAvailable")
@Timeout(value = 180, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class CliEndToEndTest {

    private static final String FLAGS = "\"compilerFlags\": [\"--release\", \"17\"]";

    private static final String CORE = "package core; public class Core { public String name() { return \"core\"; } }";
    private static final String MODEL = "package model; import core.Core; public class Model { public Core core() { return new Core(); } }";
    private static final String SERVICE = "package service; import model.Model; public class Service { public String run() { return new Model().core().name(); } }";
    private static final String CLI = "package cli; import service.Service; public class Main { public static void main(String[] a) { System.out.println(new Service().run()); } }";

    /** One deliberate error that every javac reports the same way. */
    private static final String BROKEN_MODEL = "package model; public class Model { int x = \"not an int\"; }";

    @TempDir
    Path root;

    record Outcome(int code, String out, String err) {
    }

    private Outcome cli(String... args) {
        return cli(root, args);
    }

    private static Outcome cli(Path project, String... args) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int code = new Cli(
                        BuildEngine.forProject(project),
                        new PrintStream(out, true, StandardCharsets.UTF_8),
                        new PrintStream(err, true, StandardCharsets.UTF_8))
                .run(args);
        return new Outcome(code, out.toString(StandardCharsets.UTF_8), err.toString(StandardCharsets.UTF_8));
    }

    // ---- projects ----

    private static void chainProject(Path dir) throws IOException {
        write(dir.resolve("build.json"), """
                {"targets": [
                  {"name": "core",    "sourceDirs": ["core/src"],    %1$s},
                  {"name": "model",   "sourceDirs": ["model/src"],   "dependencies": ["core"],    %1$s},
                  {"name": "service", "sourceDirs": ["service/src"], "dependencies": ["model"],   %1$s},
                  {"name": "cli",     "sourceDirs": ["cli/src"],     "dependencies": ["service"], %1$s}]}
                """.formatted(FLAGS));
        write(dir.resolve("core/src/core/Core.java"), CORE);
        write(dir.resolve("model/src/model/Model.java"), MODEL);
        write(dir.resolve("service/src/service/Service.java"), SERVICE);
        write(dir.resolve("cli/src/cli/Main.java"), CLI);
    }

    private void diamondProject() throws IOException {
        write(root.resolve("build.json"), """
                {"targets": [
                  {"name": "base",  "sourceDirs": ["base/src"],  %1$s},
                  {"name": "left",  "sourceDirs": ["left/src"],  "dependencies": ["base"],           %1$s},
                  {"name": "right", "sourceDirs": ["right/src"], "dependencies": ["base"],           %1$s},
                  {"name": "top",   "sourceDirs": ["top/src"],   "dependencies": ["left", "right"], %1$s}]}
                """.formatted(FLAGS));
        write(root.resolve("base/src/base/Base.java"), "package base; public class Base { public String name() { return \"base\"; } }");
        write(root.resolve("left/src/left/Left.java"),
                "package left; import base.Base; public class Left { public String via() { return new Base().name() + \"-left\"; } }");
        write(root.resolve("right/src/right/Right.java"),
                "package right; import base.Base; public class Right { public String via() { return new Base().name() + \"-right\"; } }");
        write(root.resolve("top/src/top/Top.java"),
                "package top; import left.Left; import right.Right; public class Top {"
                        + " public String all() { return new Left().via() + \"+\" + new Right().via(); } }");
    }

    private Path artifact(String target) {
        return root.resolve(".forgegraph/artifacts").resolve(target);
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

    private Map<String, Map<String, String>> allArtifacts(String... targets) throws IOException {
        Map<String, Map<String, String>> all = new TreeMap<>();
        for (String target : targets) {
            all.put(target, snapshot(artifact(target)));
        }
        return all;
    }

    private Object call(String className, String method, String... artifactTargets) throws Exception {
        List<URL> urls = new ArrayList<>();
        for (String target : artifactTargets) {
            urls.add(artifact(target).toUri().toURL());
        }
        try (URLClassLoader loader = new URLClassLoader(urls.toArray(new URL[0]), ClassLoader.getPlatformClassLoader())) {
            Class<?> type = loader.loadClass(className);
            return type.getMethod(method).invoke(type.getConstructor().newInstance());
        }
    }

    // ---- clean build, cache hits, source change ----

    @Test
    void aCleanBuildCompilesEveryTargetAndProducesClassesThatWorkTogether() throws Exception {
        chainProject(root);

        Outcome result = cli("run");

        assertEquals(Cli.EXIT_OK, result.code(), result.out() + result.err());
        assertEquals("""
                REBUILT  core     no previous build
                REBUILT  model    no previous build
                REBUILT  service  no previous build
                REBUILT  cli      no previous build

                Summary: 4 rebuilt, 0 skipped, 0 failed, 0 blocked
                """, result.out());
        assertEquals("", result.err());
        assertEquals("core", call("service.Service", "run", "core", "model", "service"));
    }

    @Test
    void configuredCompilerFlagsReachTheRealCompiler() throws IOException {
        chainProject(root);

        cli("run");

        assertEquals(61, majorVersion(artifact("core").resolve("core/Core.class")), "--release 17 gives class file version 61");
    }

    @Test
    void anUnchangedSecondBuildIsFullyCachedAndTouchesNothing() throws IOException {
        chainProject(root);
        cli("run");
        Map<String, Map<String, String>> artifacts = allArtifacts("core", "model", "service", "cli");

        Outcome result = cli("run");

        assertEquals(Cli.EXIT_OK, result.code());
        assertEquals("""
                SKIPPED  core     fingerprint unchanged (cache hit)
                SKIPPED  model    fingerprint unchanged (cache hit)
                SKIPPED  service  fingerprint unchanged (cache hit)
                SKIPPED  cli      fingerprint unchanged (cache hit)

                Summary: 0 rebuilt, 4 skipped, 0 failed, 0 blocked
                """, result.out());
        assertEquals(artifacts, allArtifacts("core", "model", "service", "cli"));
    }

    @Test
    void aSourceChangeRebuildsTheAffectedTargetsAndNotCore() throws Exception {
        chainProject(root);
        cli("run");
        Map<String, String> coreBefore = snapshot(artifact("core"));
        write(root.resolve("model/src/model/Model.java"),
                MODEL.replace("public Core core()", "public String tag() { return \"v2\"; } public Core core()"));

        Outcome result = cli("run");

        assertEquals(Cli.EXIT_OK, result.code(), result.out());
        assertEquals("""
                SKIPPED  core     fingerprint unchanged (cache hit)
                REBUILT  model    source fingerprint changed (sources or compiler flags)
                REBUILT  service  dependency [model] was rebuilt
                REBUILT  cli      dependency [service] was rebuilt

                Summary: 3 rebuilt, 1 skipped, 0 failed, 0 blocked
                """, result.out());
        assertEquals(coreBefore, snapshot(artifact("core")), "core must not be rebuilt");
        assertEquals("v2", call("model.Model", "tag", "core", "model"));
    }

    @Test
    void aDeletedArtifactIsRebuiltIdentically() throws IOException {
        chainProject(root);
        cli("run");
        Map<String, Map<String, String>> before = allArtifacts("core", "model", "service", "cli");
        try (Stream<Path> walk = Files.walk(artifact("service"))) {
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
        assertEquals(before, allArtifacts("core", "model", "service", "cli"), "javac is deterministic: byte-identical");
    }

    // ---- compilation failure, blocking, recovery ----

    @Test
    void aCompileErrorShowsJavacsDiagnosticsWithProjectRelativePathsAndBlocksDependents() throws IOException {
        chainProject(root);
        cli("run");
        Map<String, Map<String, String>> before = allArtifacts("core", "model", "service", "cli");
        write(root.resolve("model/src/model/Model.java"), BROKEN_MODEL);

        Outcome result = cli("run");

        assertEquals(Cli.EXIT_BUILD_FAILED, result.code());
        assertEquals("", result.err());
        List<String> lines = result.out().lines().toList();
        assertEquals("SKIPPED  core     fingerprint unchanged (cache hit)", lines.get(0));
        assertEquals("FAILED   model    compilation failed (javac exit code 1)", lines.get(1));
        assertEquals("    model/src/model/Model.java:1: error: incompatible types: String cannot be converted to int",
                lines.get(2), "javac's own words, with the path relative to the project");
        assertTrue(result.out().contains("    1 error"), result.out());
        assertTrue(result.out().contains("""
                BLOCKED  service  dependency [model] failed to compile
                BLOCKED  cli      dependency [service] did not build (root cause: [model] failed to compile)

                Summary: 0 rebuilt, 1 skipped, 1 failed, 2 blocked
                """), result.out());
        assertFalse(result.out().contains(root.toString()), "no absolute path may leak into the output");

        assertEquals(before, allArtifacts("core", "model", "service", "cli"),
                "every previous artifact, model's included, survives the failed build");
    }

    @Test
    void afterRestoringTheBrokenSourceTheOldArtifactsAreStillValidAndNothingRebuilds() throws IOException {
        chainProject(root);
        cli("run");
        write(root.resolve("model/src/model/Model.java"), BROKEN_MODEL);
        assertEquals(Cli.EXIT_BUILD_FAILED, cli("run").code());

        write(root.resolve("model/src/model/Model.java"), MODEL);
        Outcome recovered = cli("run");

        assertEquals(Cli.EXIT_OK, recovered.code());
        assertTrue(recovered.out().endsWith("Summary: 0 rebuilt, 4 skipped, 0 failed, 0 blocked\n"), recovered.out());
    }

    @Test
    void afterFixingTheBrokenSourceWithNewCodeTheAffectedTargetsRebuild() throws Exception {
        chainProject(root);
        cli("run");
        write(root.resolve("model/src/model/Model.java"), BROKEN_MODEL);
        cli("run");

        write(root.resolve("model/src/model/Model.java"),
                MODEL.replace("public Core core()", "public String tag() { return \"fixed\"; } public Core core()"));
        Outcome recovered = cli("run");

        assertEquals(Cli.EXIT_OK, recovered.code(), recovered.out());
        assertEquals("""
                SKIPPED  core     fingerprint unchanged (cache hit)
                REBUILT  model    source fingerprint changed (sources or compiler flags)
                REBUILT  service  dependency [model] was rebuilt
                REBUILT  cli      dependency [service] was rebuilt

                Summary: 3 rebuilt, 1 skipped, 0 failed, 0 blocked
                """, recovered.out());
        assertEquals("fixed", call("model.Model", "tag", "core", "model"));
    }

    @Test
    void aFailedFirstBuildLeavesNoArtifactsAndTheNextRunBuildsEverythingOnceFixed() throws IOException {
        chainProject(root);
        write(root.resolve("core/src/core/Core.java"), "package core; public class Core { int x = \"s\"; }");

        Outcome failed = cli("run");

        assertEquals(Cli.EXIT_BUILD_FAILED, failed.code());
        assertTrue(failed.out().startsWith("FAILED   core     compilation failed (javac exit code 1)\n"), failed.out());
        assertTrue(failed.out().endsWith("Summary: 0 rebuilt, 0 skipped, 1 failed, 3 blocked\n"), failed.out());
        assertFalse(Files.exists(root.resolve(".forgegraph/artifacts")), "nothing was built, so nothing was stored");
        assertFalse(Files.exists(root.resolve(".forgegraph/staging/core")));
        assertTrue(cli("status").out().contains("Recorded targets: 0"));

        write(root.resolve("core/src/core/Core.java"), CORE);
        Outcome fixed = cli("run");

        assertEquals(Cli.EXIT_OK, fixed.code());
        assertTrue(fixed.out().endsWith("Summary: 4 rebuilt, 0 skipped, 0 failed, 0 blocked\n"), fixed.out());
    }

    // ---- diamond and disconnected ----

    @Test
    void aDiamondBuildsInParallelAndTheClassesLinkUp() throws Exception {
        diamondProject();

        Outcome result = cli("run");

        assertEquals(Cli.EXIT_OK, result.code(), result.out());
        assertEquals("""
                REBUILT  base   no previous build
                REBUILT  left   no previous build
                REBUILT  right  no previous build
                REBUILT  top    no previous build

                Summary: 4 rebuilt, 0 skipped, 0 failed, 0 blocked
                """, result.out());
        assertEquals("base-left+base-right", call("top.Top", "all", "base", "left", "right", "top"));
    }

    @Test
    void changingOneBranchOfADiamondRebuildsThatBranchAndTheJoinOnly() throws IOException {
        diamondProject();
        cli("run");
        write(root.resolve("left/src/left/Left.java"),
                "package left; import base.Base; public class Left { public String via() { return new Base().name() + \"-LEFT\"; } }");

        Outcome result = cli("run");

        assertEquals("""
                SKIPPED  base   fingerprint unchanged (cache hit)
                REBUILT  left   source fingerprint changed (sources or compiler flags)
                SKIPPED  right  fingerprint unchanged (cache hit)
                REBUILT  top    dependency [left] was rebuilt

                Summary: 2 rebuilt, 2 skipped, 0 failed, 0 blocked
                """, result.out());
    }

    @Test
    void aFailureInTheSharedBaseOfADiamondBlocksBothBranchesAndTheJoin() throws IOException {
        diamondProject();
        cli("run");
        write(root.resolve("base/src/base/Base.java"), "package base; public class Base { int x = \"s\"; }");

        Outcome result = cli("run");

        assertEquals(Cli.EXIT_BUILD_FAILED, result.code());
        assertTrue(result.out().contains("FAILED   base   compilation failed (javac exit code 1)"), result.out());
        assertTrue(result.out().contains("BLOCKED  left   dependency [base] failed to compile"), result.out());
        assertTrue(result.out().contains("BLOCKED  right  dependency [base] failed to compile"), result.out());
        assertTrue(result.out().contains(
                "BLOCKED  top    dependencies [left, right] did not build (root cause: [base] failed to compile)"), result.out());
    }

    @Test
    void disconnectedTargetsBuildAndRebuildIndependently() throws IOException {
        write(root.resolve("build.json"), """
                {"targets": [
                  {"name": "a", "sourceDirs": ["a/src"]},
                  {"name": "b", "sourceDirs": ["b/src"]},
                  {"name": "c", "sourceDirs": ["c/src"]}]}""");
        for (String name : List.of("a", "b", "c")) {
            write(root.resolve(name + "/src/p" + name + "/T.java"), "package p" + name + "; public class T {}");
        }
        assertEquals(Cli.EXIT_OK, cli("run").code());
        write(root.resolve("b/src/pb/T.java"), "package pb; public class T { int changed; }");

        Outcome result = cli("run");

        assertEquals("""
                SKIPPED  a  fingerprint unchanged (cache hit)
                REBUILT  b  source fingerprint changed (sources or compiler flags)
                SKIPPED  c  fingerprint unchanged (cache hit)

                Summary: 1 rebuilt, 2 skipped, 0 failed, 0 blocked
                """, result.out());
    }

    // ---- the other commands on a real project ----

    @Test
    void affectedExplainStatusAndCleanWorkOnARealBuild() throws IOException {
        chainProject(root);
        assertEquals(Cli.EXIT_OK, cli("run").code());

        assertEquals("""
                Targets affected by 'core':
                  cli
                  model
                  service
                """, cli("affected", "core").out());

        write(root.resolve("model/src/model/Model.java"),
                MODEL.replace("public Core core()", "public String tag() { return \"v2\"; } public Core core()"));
        assertEquals("""
                Target:   cli
                Decision: REBUILD
                Reason:   dependency [service] will be rebuilt
                Trace:
                  cli: dependency [service] will be rebuilt
                  service: dependency [model] will be rebuilt
                  model: source fingerprint changed (sources or compiler flags)
                """, cli("explain", "cli").out());
        assertEquals("""
                Target:   core
                Decision: SKIP
                Reason:   fingerprint unchanged (cache hit)
                """, cli("explain", "core").out());

        String status = cli("status").out();
        assertTrue(status.contains("Recorded targets: 4"), status);
        assertEquals(4, status.lines().filter(line -> line.contains("SUCCESS  artifact ok")).count(), status);

        Outcome clean = cli("clean");
        assertEquals(Cli.EXIT_OK, clean.code());
        assertTrue(clean.out().startsWith("Removed .forgegraph ("), clean.out());
        assertFalse(Files.exists(root.resolve(".forgegraph")));
        assertTrue(Files.exists(root.resolve("build.json")));
        assertTrue(cli("run").out().endsWith("Summary: 4 rebuilt, 0 skipped, 0 failed, 0 blocked\n"));
    }

    @Test
    void explainingDoesNotChangeAnythingOnDisk() throws IOException {
        chainProject(root);
        cli("run");
        Map<String, Map<String, String>> before = allArtifacts("core", "model", "service", "cli");
        byte[] state = Files.readAllBytes(root.resolve(".forgegraph/state.json"));
        write(root.resolve("core/src/core/Core.java"), CORE.replace("\"core\"", "\"core2\""));

        cli("explain", "cli");
        cli("status");
        cli("affected", "core");

        assertEquals(before, allArtifacts("core", "model", "service", "cli"));
        assertArrayEquals(state, Files.readAllBytes(root.resolve(".forgegraph/state.json")));
    }

    @Test
    void initThenBuildingARealSingleTargetProject() throws Exception {
        assertEquals(Cli.EXIT_OK, cli("init").code());
        write(root.resolve("src/app/App.java"), "package app; public class App { public String hi() { return \"hi\"; } }");

        Outcome result = cli("run");

        assertEquals(Cli.EXIT_OK, result.code(), result.out() + result.err());
        assertEquals("""
                REBUILT  app  no previous build

                Summary: 1 rebuilt, 0 skipped, 0 failed, 0 blocked
                """, result.out());
        assertEquals("hi", call("app.App", "hi", "app"));
    }

    @Test
    void aMissingSourceDirectoryIsAnInvalidProjectNotABuildFailure() throws IOException {
        chainProject(root);
        try (Stream<Path> walk = Files.walk(root.resolve("model"))) {
            for (Path path : (Iterable<Path>) walk.sorted(Comparator.reverseOrder())::iterator) {
                Files.delete(path);
            }
        }

        Outcome result = cli("run");

        assertEquals(Cli.EXIT_INVALID, result.code());
        assertEquals("Error: Cannot plan the build:\n  model: Invalid source directories: model/src (does not exist)\n", result.err());
        assertFalse(Files.exists(root.resolve(".forgegraph")));
    }

    // ---- determinism ----

    @Test
    void theSameFailureInTwoDirectoriesPrintsIdenticalOutput(@TempDir Path other) throws IOException {
        chainProject(root);
        chainProject(other);
        write(root.resolve("model/src/model/Model.java"), BROKEN_MODEL);
        write(other.resolve("model/src/model/Model.java"), BROKEN_MODEL);

        Outcome one = cli(root, "run");
        Outcome two = cli(other, "run");

        assertEquals(Cli.EXIT_BUILD_FAILED, one.code());
        assertEquals(one, two, "compiler diagnostics must not depend on where the project lives");
    }

    @Test
    void repeatedCleanAndBuildCyclesGiveIdenticalOutputAndByteIdenticalArtifacts() throws IOException {
        chainProject(root);
        Outcome firstBuild = cli("run");
        Map<String, Map<String, String>> firstArtifacts = allArtifacts("core", "model", "service", "cli");

        for (int cycle = 0; cycle < 3; cycle++) {
            assertEquals(Cli.EXIT_OK, cli("clean").code());
            Outcome build = cli("run");
            assertEquals(firstBuild, build, "cycle " + cycle);
            assertEquals(firstArtifacts, allArtifacts("core", "model", "service", "cli"), "cycle " + cycle);
            assertEquals(cli("run").out().lines().filter(l -> l.startsWith("SKIPPED")).count(), 4);
        }
    }
}
