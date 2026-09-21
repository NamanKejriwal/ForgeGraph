package com.forgegraph.audit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeFalse;

import com.forgegraph.cli.Cli;
import com.forgegraph.engine.BuildEngine;
import com.forgegraph.engine.CleanResult;
import com.forgegraph.engine.FakeCompiler;
import com.forgegraph.engine.PlanningException;
import com.forgegraph.engine.RunResult;
import com.forgegraph.engine.TestProject;
import com.forgegraph.exec.TaskState;
import com.forgegraph.explain.TargetReport;
import com.forgegraph.scan.ScanException;
import com.forgegraph.scan.SourceScanner;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * What ForgeGraph will and will not read, write and delete. The rules being checked:
 * <ul>
 *   <li>{@code clean} removes {@code .forgegraph} and nothing else, and never follows a link out of it;</li>
 *   <li>a link planted inside the cache is never followed for a write or a delete;</li>
 *   <li>source directories cannot reach outside the project by any spelling;</li>
 *   <li>names taken from the command line are only ever looked up, never turned into paths.</li>
 * </ul>
 */
@Timeout(value = 120, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class PathSafetyAuditTest {

    @TempDir
    Path root;

    private static boolean windows() {
        return System.getProperty("os.name").toLowerCase().contains("win");
    }

    private RunResult run() {
        return new BuildEngine(root, FakeCompiler.succeeding(), 4).run();
    }

    private static Map<String, String> snapshot(Path dir) throws IOException {
        Map<String, String> files = new TreeMap<>();
        if (!Files.exists(dir, LinkOption.NOFOLLOW_LINKS)) {
            return files;
        }
        try (Stream<Path> walk = Files.walk(dir)) {
            for (Path path : (Iterable<Path>) walk::iterator) {
                files.put(dir.relativize(path).toString(), Files.isRegularFile(path) ? Files.readString(path) : "<dir>");
            }
        }
        return files;
    }

    // =====================================================================================================
    // clean
    // =====================================================================================================

    @Test
    void cleanRemovesTheCacheAndTouchesNothingElseAnywhereInTheTree() throws IOException {
        TestProject project = TestProject.chain(root);
        run();
        Files.writeString(root.resolve("notes.txt"), "keep");
        Files.writeString(root.resolve(".forgegraph2"), "keep");
        Files.writeString(root.resolve(".forgegraph.bak"), "keep");
        Files.writeString(root.resolve("core/.forgegraph"), "a file with the same name in a sub-directory");
        Files.createDirectories(root.resolve("nested/.forgegraph"));
        Files.writeString(root.resolve("nested/.forgegraph/state.json"), "someone else's cache");
        Map<String, String> outsideCache = snapshot(root);
        outsideCache.keySet().removeIf(name -> name.equals(".forgegraph") || name.startsWith(".forgegraph" + java.io.File.separator));

        CleanResult result = new BuildEngine(root, FakeCompiler.succeeding(), 2).clean();

        assertTrue(result.removed());
        assertFalse(Files.exists(project.cacheDir()));
        assertEquals(outsideCache, snapshot(root), "every other file, in every directory, is exactly as it was");
    }

    @Test
    void cleanNeverFollowsTheCacheDirectoryItselfOutOfTheProject() throws IOException {
        assumeFalse(windows(), "symbolic links need privileges on Windows");
        TestProject.chain(root);
        Path outside = Files.createDirectories(root.resolve("outside"));
        Files.writeString(outside.resolve("precious.txt"), "PRECIOUS");
        Files.writeString(outside.resolve("state.json"), "PRECIOUS TOO");
        Files.createSymbolicLink(root.resolve(".forgegraph"), outside);

        new BuildEngine(root, FakeCompiler.succeeding(), 2).clean();

        assertFalse(Files.exists(root.resolve(".forgegraph"), LinkOption.NOFOLLOW_LINKS), "the link itself is removed");
        assertEquals("PRECIOUS", Files.readString(outside.resolve("precious.txt")));
        assertEquals("PRECIOUS TOO", Files.readString(outside.resolve("state.json")));
    }

    @Test
    void cleanNeverFollowsLinksInsideTheCache() throws IOException {
        assumeFalse(windows(), "symbolic links need privileges on Windows");
        TestProject.chain(root);
        run();
        Path outside = Files.createDirectories(root.resolve("outside"));
        Files.writeString(outside.resolve("precious.txt"), "PRECIOUS");
        Files.createSymbolicLink(root.resolve(".forgegraph/artifacts/linked"), outside);          // a link to a directory
        Files.createSymbolicLink(root.resolve(".forgegraph/staging-file"), outside.resolve("precious.txt")); // a link to a file
        Files.createSymbolicLink(root.resolve(".forgegraph/dangling"), root.resolve("does-not-exist"));

        new BuildEngine(root, FakeCompiler.succeeding(), 2).clean();

        assertFalse(Files.exists(root.resolve(".forgegraph"), LinkOption.NOFOLLOW_LINKS));
        assertEquals("PRECIOUS", Files.readString(outside.resolve("precious.txt")));
    }

    @Test
    void cleanWorksWhenTheProjectRootIsItselfReachedThroughALink(@TempDir Path elsewhere) throws IOException {
        assumeFalse(windows(), "symbolic links need privileges on Windows");
        TestProject.chain(elsewhere);
        new BuildEngine(elsewhere, FakeCompiler.succeeding(), 2).run();
        Path viaLink = root.resolve("project-link");
        Files.createSymbolicLink(viaLink, elsewhere);

        CleanResult result = new BuildEngine(viaLink, FakeCompiler.succeeding(), 2).clean();

        assertTrue(result.removed());
        assertFalse(Files.exists(elsewhere.resolve(".forgegraph")));
        assertTrue(Files.exists(elsewhere.resolve("build.json")));
        assertTrue(Files.exists(elsewhere.resolve("core/src/S.java")));
    }

    // =====================================================================================================
    // init
    // =====================================================================================================

    @Test
    void initNeverWritesThroughALinkAtBuildJson() throws IOException {
        assumeFalse(windows(), "symbolic links need privileges on Windows");
        Path victim = root.resolve("victim.txt");
        Files.writeString(victim, "PRECIOUS");
        Files.createSymbolicLink(root.resolve("build.json"), victim);

        assertThrows(com.forgegraph.config.ConfigException.class, () -> new BuildEngine(root, FakeCompiler.succeeding(), 1).init());

        assertEquals("PRECIOUS", Files.readString(victim));
    }

    @Test
    void initNeverWritesThroughADanglingLinkAtBuildJson() throws IOException {
        assumeFalse(windows(), "symbolic links need privileges on Windows");
        Path target = root.resolve("created-through-the-link.json");
        Files.createSymbolicLink(root.resolve("build.json"), target);

        assertThrows(com.forgegraph.config.ConfigException.class, () -> new BuildEngine(root, FakeCompiler.succeeding(), 1).init());

        assertFalse(Files.exists(target));
    }

    // =====================================================================================================
    // Source directories
    // =====================================================================================================

    @ParameterizedTest(name = "sourceDirs [{0}]")
    @ValueSource(strings = {"..", "../", "../sibling", "a/../../sibling", "./../sibling", "a/b/../../../sibling",
            "src/../..", "/", "/etc", "/tmp", "//tmp"})
    void noSpellingOfADirectoryOutsideTheProjectIsAccepted(String sourceDir) throws IOException {
        Path project = Files.createDirectories(root.resolve("project"));
        Files.createDirectories(root.resolve("sibling"));
        Files.writeString(root.resolve("sibling/Evil.java"), "class Evil {}");

        ScanException e = assertThrows(ScanException.class, () -> SourceScanner.scan(project, List.of(sourceDir)));

        assertTrue(e.getMessage().contains("outside the project root") || e.getMessage().contains("does not exist"), e.getMessage());
    }

    @Test
    void anAbsolutePathThatPointsInsideTheProjectIsFineAndGivesRelativeNames() throws IOException {
        Path project = Files.createDirectories(root.resolve("project"));
        Files.createDirectories(project.resolve("src"));
        Files.writeString(project.resolve("src/A.java"), "class A {}");

        var files = SourceScanner.scan(project, List.of(project.resolve("src").toString()));

        assertEquals(List.of("src/A.java"), files.stream().map(f -> f.relativePath()).toList());
    }

    @Test
    void aSourceDirectoryThatIsALinkToADirectoryIsRefusedNotFollowed() throws IOException {
        assumeFalse(windows(), "symbolic links need privileges on Windows");
        Path project = Files.createDirectories(root.resolve("project"));
        Path outside = Files.createDirectories(root.resolve("outside/src"));
        Files.writeString(outside.resolve("Ext.java"), "class Ext {}");
        Files.createSymbolicLink(project.resolve("linked"), outside);
        Files.writeString(project.resolve("build.json"), "{\"targets\": [{\"name\": \"a\", \"sourceDirs\": [\"linked\"]}]}");
        FakeCompiler compiler = FakeCompiler.succeeding();

        PlanningException e = assertThrows(PlanningException.class, () -> new BuildEngine(project, compiler, 1).run());

        assertTrue(e.getMessage().contains("a: no .java files found in [linked]"), e.getMessage());
        assertEquals(List.of(), compiler.requests(), "files behind a link were not compiled");
    }

    @Test
    void aSourceFileThatIsALinkIsReadThroughAndTracksItsTargetsContent() throws IOException {
        assumeFalse(windows(), "symbolic links need privileges on Windows");
        TestProject project = TestProject.chain(root);
        Path shared = Files.writeString(root.resolve("shared-source.txt"), "class core { int v1; }");
        Files.delete(project.sourceFile("core"));
        Files.createSymbolicLink(project.sourceFile("core"), shared);
        run();
        assertTrue(run().reports().stream().allMatch(r -> r.state() == TaskState.SKIPPED));

        Files.writeString(shared, "class core { int v2; }"); // the file behind the link changes

        RunResult result = run();
        assertEquals(List.of("core", "model", "service", "cli"), result.reports().stream()
                .filter(r -> r.state() == TaskState.SUCCESS).map(TargetReport::target).toList(),
                "a link's content is the source, so changing it rebuilds");
    }

    @Test
    void theCacheDirectoryInsideASourceDirectoryIsNeverPartOfTheInput() throws IOException {
        // sourceDirs [.] scans the whole project, including .forgegraph. Only .java files count, and the cache
        // holds none, so building must not change the fingerprint of the very target that owns the cache.
        Files.writeString(root.resolve("build.json"), "{\"targets\": [{\"name\": \"all\", \"sourceDirs\": [\".\"]}]}");
        Files.createDirectories(root.resolve("pkg"));
        Files.writeString(root.resolve("pkg/A.java"), "class A {}");

        assertEquals(TaskState.SUCCESS, run().reports().get(0).state());
        assertEquals(TaskState.SKIPPED, run().reports().get(0).state(), "the first build's own output must not invalidate it");
        assertEquals(TaskState.SKIPPED, run().reports().get(0).state());
    }

    // =====================================================================================================
    // Names from the command line
    // =====================================================================================================

    @ParameterizedTest(name = "argument [{0}]")
    @ValueSource(strings = {"../core", "/etc/passwd", "core/../core", "core/", ".", "..", "", " ", "CORE", "core ", "*", "core\nError: fake"})
    void aTargetNameFromTheCommandLineIsOnlyLookedUpNeverUsedAsAPath(String argument) throws IOException {
        TestProject.chain(root);
        new BuildEngine(root, FakeCompiler.succeeding(), 2).run();
        Map<String, String> before = snapshot(root);
        ByteArrayOutputStream err = new ByteArrayOutputStream();

        int explain = new Cli(new BuildEngine(root, FakeCompiler.succeeding(), 1), new PrintStream(new ByteArrayOutputStream()),
                new PrintStream(err, true, StandardCharsets.UTF_8)).run("explain", argument);
        int affected = new Cli(new BuildEngine(root, FakeCompiler.succeeding(), 1), new PrintStream(new ByteArrayOutputStream()),
                new PrintStream(err, true, StandardCharsets.UTF_8)).run("affected", argument);

        assertEquals(Cli.EXIT_INVALID, explain);
        assertEquals(Cli.EXIT_INVALID, affected);
        assertEquals(before, snapshot(root), "nothing on disk may change because of a name someone typed");
    }

    @Test
    void aNameThatIsNotATargetGetsTheSameAnswerNoMatterWhatItLooksLike() throws IOException {
        TestProject.chain(root);
        ByteArrayOutputStream err = new ByteArrayOutputStream();

        new Cli(new BuildEngine(root, FakeCompiler.succeeding(), 1), new PrintStream(new ByteArrayOutputStream()),
                new PrintStream(err, true, StandardCharsets.UTF_8)).run("explain", "../../../etc/passwd");

        assertEquals("Error: Unknown target '../../../etc/passwd'. Defined targets: cli, core, model, service\n",
                err.toString(StandardCharsets.UTF_8));
    }

    private static void deleteTree(Path dir) throws IOException {
        try (Stream<Path> walk = Files.walk(dir)) {
            for (Path path : (Iterable<Path>) walk.sorted(Comparator.reverseOrder())::iterator) {
                Files.delete(path);
            }
        }
    }

    @Test
    void theProjectDirectoryCanBeMovedAndTheCacheStillWorks(@TempDir Path other) throws IOException {
        TestProject.chain(root);
        run();
        Path moved = other.resolve("moved project");
        Files.move(root, moved, java.nio.file.StandardCopyOption.ATOMIC_MOVE);
        try {
            RunResult result = new BuildEngine(moved, FakeCompiler.succeeding(), 2).run();

            assertTrue(result.reports().stream().allMatch(r -> r.state() == TaskState.SKIPPED),
                    "paths in the state are relative to the cache, so moving the project keeps it valid");
        } finally {
            deleteTree(moved);
            Files.createDirectories(root);
        }
    }
}
