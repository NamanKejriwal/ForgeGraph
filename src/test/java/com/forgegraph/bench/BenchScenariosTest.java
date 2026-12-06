package com.forgegraph.bench;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.forgegraph.cli.Cli;
import com.forgegraph.engine.BuildEngine;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.api.io.TempDir;

/**
 * Checks the benchmark's ground truth: the generated projects have the shape we think they have, and ForgeGraph
 * rebuilds exactly the targets it should in every benchmark scenario.
 */
class BenchScenariosTest {

    @TempDir
    Path dir;

    @Test
    void tenTargetProjectHasFiveLayersOfTwoAndEachTargetDependsOnBothTargetsBelow() throws Exception {
        ProjectGenerator.Project project = ProjectGenerator.generate(dir, 10);

        // Worked out by hand: layer k holds t(2k) and t(2k+1); with a width of 2, "position j and j+1" below is
        // both targets of the layer below.
        assertEquals(List.of(), project.dependencies().get("t000"));
        assertEquals(List.of(), project.dependencies().get("t001"));
        assertEquals(List.of("t000", "t001"), project.dependencies().get("t002"));
        assertEquals(List.of("t006", "t007"), project.dependencies().get("t009"));
        assertEquals("t000", project.core());
        assertEquals("t009", project.leaf());

        assertEquals(Set.of("t009"), project.expectedRebuild("t009"));
        // Everything but t001 sits above t000.
        assertEquals(Set.of("t000", "t002", "t003", "t004", "t005", "t006", "t007", "t008", "t009"),
                project.expectedRebuild("t000"));
        assertEquals(50, project.sourceFiles().size());
    }

    @Test
    @EnabledIf("com.forgegraph.compile.Javac#isAvailable")
    void everyBenchmarkScenarioRebuildsExactlyTheExpectedTargetsAndMatchesACleanBuild() throws Exception {
        ProjectGenerator.Project project = ProjectGenerator.generate(dir.resolve("project"), 10);
        Set<String> all = project.dependencies().keySet();

        assertEquals(all, run(project), "clean build");
        assertEquals(Set.of(), run(project), "no change");

        ProjectGenerator.editCode(project, project.leaf(), 1);
        assertEquals(Set.of("t009"), run(project), "code edit in the leaf");

        ProjectGenerator.editCode(project, project.core(), 1);
        assertEquals(project.expectedRebuild("t000"), run(project), "code edit in the core");

        ProjectGenerator.editComment(project, project.core(), 1);
        assertEquals(project.expectedRebuild("t000"), run(project), "comment edit in the core");

        Path copy = dir.resolve("copy");
        BenchSupport.copySources(project.root(), copy);
        assertEquals(all, BenchSupport.rebuiltTargets(cli(copy)), "clean build of the copy");
        assertTrue(BenchSupport.sameTree(artifacts(project.root()), artifacts(copy)),
                "incremental artifacts differ from a clean build");
    }

    @Test
    void sameTreeNoticesOneChangedByte() throws Exception {
        Path a = dir.resolve("a");
        Path b = dir.resolve("b");
        Files.createDirectories(a.resolve("x"));
        Files.createDirectories(b.resolve("x"));
        Files.write(a.resolve("x/C.class"), new byte[] {1, 2, 3});
        Files.write(b.resolve("x/C.class"), new byte[] {1, 2, 3});
        assertTrue(BenchSupport.sameTree(a, b));

        Files.write(b.resolve("x/C.class"), new byte[] {1, 2, 4});
        assertFalse(BenchSupport.sameTree(a, b));

        Files.write(b.resolve("x/C.class"), new byte[] {1, 2, 3});
        Files.write(b.resolve("x/Extra.class"), new byte[] {1});
        assertFalse(BenchSupport.sameTree(a, b));
    }

    @Test
    void rebuiltTargetsReadsOnlyTheRebuiltLinesOfARunReport() {
        List<String> report = List.of(
                "REBUILT  t000  source fingerprint changed (sources or compiler flags)",
                "SKIPPED  t001  fingerprint unchanged (cache hit)",
                "REBUILT  t002  dependency [t000] was rebuilt",
                "",
                "Summary: 2 rebuilt, 1 skipped, 0 failed, 0 blocked");
        assertEquals(Set.of("t000", "t002"), BenchSupport.rebuiltTargets(report));
    }

    private Set<String> run(ProjectGenerator.Project project) {
        return BenchSupport.rebuiltTargets(cli(project.root()));
    }

    /** Runs "run" through the real CLI and returns the report lines; fails the test on a non-zero exit code. */
    private static List<String> cli(Path root) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        int code = new Cli(BuildEngine.forProject(root), new PrintStream(out, true, StandardCharsets.UTF_8),
                new PrintStream(out, true, StandardCharsets.UTF_8)).run("run");
        String text = out.toString(StandardCharsets.UTF_8);
        assertEquals(0, code, text);
        return text.lines().toList();
    }

    private static Path artifacts(Path root) {
        return root.resolve(".forgegraph").resolve("artifacts");
    }
}
