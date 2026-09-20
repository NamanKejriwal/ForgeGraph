package com.forgegraph.engine;

import static com.forgegraph.compile.Javac.write;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.forgegraph.cache.ArtifactCache;
import com.forgegraph.cache.CacheLookup;
import com.forgegraph.cache.StateStore;
import com.forgegraph.compile.JavacCompiler;
import com.forgegraph.exec.TaskState;
import com.forgegraph.fingerprint.Fingerprinter;
import com.forgegraph.graph.DependencyGraph;
import com.forgegraph.graph.TopologicalSorter;
import com.forgegraph.plan.BuildPlan;
import com.forgegraph.plan.Decision;
import com.forgegraph.plan.IncrementalPlanner;
import com.forgegraph.plan.PlanAction;
import com.forgegraph.scan.SourceFile;
import com.forgegraph.scan.SourceScanner;
import java.io.IOException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.api.io.TempDir;

/**
 * The whole stack on a real project with the real {@code javac}: scan, fingerprint, plan, then compile through
 * the scheduler. The project is a diamond, so {@code left} and {@code right} are free to compile at the same
 * time while {@code top} must wait for both.
 *
 * <pre>
 *        top
 *       /   \
 *    left   right
 *       \   /
 *        base
 * </pre>
 */
@EnabledIf("com.forgegraph.compile.Javac#isAvailable")
@Timeout(value = 120, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class ParallelBuildIntegrationTest {

    private static final List<String> FLAGS = List.of("--release", "17");

    private static final Map<String, String> SOURCES = Map.of(
            "base", "package base; public class Base { public String name() { return \"base\"; } }",
            "left", "package left; import base.Base; public class Left { public String via() { return new Base().name() + \"-left\"; } }",
            "right", "package right; import base.Base; public class Right { public String via() { return new Base().name() + \"-right\"; } }",
            "top", "package top; import left.Left; import right.Right; public class Top {"
                    + " public String all() { return new Left().via() + \"+\" + new Right().via(); } }");

    private static final Map<String, String> CLASS_NAMES = Map.of(
            "base", "base/Base.class", "left", "left/Left.class", "right", "right/Right.class", "top", "top/Top.class");

    @TempDir
    Path root;

    Path cacheDir;
    ArtifactCache cache;
    StateStore store;
    PlanExecutor executor;

    final DependencyGraph graph = new DependencyGraph(Map.of(
            "base", List.of(),
            "left", List.of("base"),
            "right", List.of("base"),
            "top", List.of("left", "right")));

    @BeforeEach
    void setUp() throws IOException {
        cacheDir = root.resolve(".forgegraph");
        cache = new ArtifactCache(cacheDir);
        store = new StateStore(cacheDir);
        executor = new PlanExecutor(graph, new TargetBuilder(graph, cache, store, new JavacCompiler()), 4);
        for (Map.Entry<String, String> entry : SOURCES.entrySet()) {
            write(sourceFileOf(entry.getKey()), entry.getValue());
        }
    }

    private Path sourceFileOf(String target) {
        String className = CLASS_NAMES.get(target).replace(".class", ".java");
        return root.resolve(target).resolve("src").resolve(className);
    }

    private Map<String, List<SourceFile>> scanAll() {
        Map<String, List<SourceFile>> sources = new TreeMap<>();
        for (String target : graph.targets()) {
            sources.put(target, SourceScanner.scan(root, List.of(target + "/src")));
        }
        return sources;
    }

    private BuildPlan currentPlan(Map<String, List<SourceFile>> sources) {
        Map<String, String> fingerprints = new HashMap<>();
        for (String target : TopologicalSorter.sort(graph)) {
            Map<String, String> dependencyFingerprints = new HashMap<>();
            graph.dependenciesOf(target).forEach(d -> dependencyFingerprints.put(d, fingerprints.get(d)));
            fingerprints.put(target, Fingerprinter.fingerprint(sources.get(target), FLAGS, dependencyFingerprints));
        }
        Map<String, CacheLookup> lookups = new HashMap<>();
        graph.targets().forEach(target -> lookups.put(target, cache.lookup(store.load(), target, fingerprints.get(target))));
        return IncrementalPlanner.plan(graph, fingerprints, lookups);
    }

    private ExecutionSummary run() {
        Map<String, List<SourceFile>> sources = scanAll();
        BuildPlan plan = currentPlan(sources);
        Map<String, BuildTask> tasks = new TreeMap<>();
        for (Decision decision : plan.decisions()) {
            if (decision.action() == PlanAction.BUILD) {
                tasks.put(decision.target(), new BuildTask(decision, sources.get(decision.target()), FLAGS));
            }
        }
        return executor.execute(plan, tasks);
    }

    // ---- a real parallel build ----

    @Test
    void theWholeDiamondCompilesThroughTheSchedulerAndTheClassesWorkTogether() throws Exception {
        ExecutionSummary summary = run();

        assertTrue(summary.succeeded(), summary.outcomes().toString());
        assertEquals(List.of("base", "left", "right", "top"), summary.built());
        for (String target : graph.targets()) {
            assertTrue(Files.isRegularFile(cache.artifactDir(target).resolve(CLASS_NAMES.get(target))), target);
        }

        // top was compiled against both branches, and every branch against base: the classes really link up.
        List<URL> classpath = new ArrayList<>();
        for (String target : graph.targets()) {
            classpath.add(cache.artifactDir(target).toUri().toURL());
        }
        try (URLClassLoader loader =
                new URLClassLoader(classpath.toArray(new URL[0]), ClassLoader.getPlatformClassLoader())) {
            Class<?> top = loader.loadClass("top.Top");
            Object answer = top.getMethod("all").invoke(top.getConstructor().newInstance());
            assertEquals("base-left+base-right", answer);
        }
    }

    @Test
    void aSecondRunWithNoChangesCompilesNothing() {
        run();

        ExecutionSummary second = run();

        assertTrue(second.succeeded());
        assertEquals(List.of(), second.built());
        assertEquals(List.of("base", "left", "right", "top"), second.skipped());
    }

    @Test
    void changingTheSharedBaseRebuildsEveryBranchAndTheJoin() throws IOException {
        run();

        write(sourceFileOf("base"), SOURCES.get("base").replace("\"base\"", "\"base2\""));
        ExecutionSummary summary = run();

        assertTrue(summary.succeeded(), summary.outcomes().toString());
        assertEquals(List.of("base", "left", "right", "top"), summary.built());
    }

    @Test
    void changingOneBranchLeavesTheOtherBranchCached() throws IOException {
        run();

        write(sourceFileOf("left"), SOURCES.get("left").replace("-left", "-LEFT"));
        ExecutionSummary summary = run();

        assertEquals(List.of("left", "top"), summary.built());
        assertEquals(List.of("base", "right"), summary.skipped());
    }

    // ---- a real compile error ----

    @Test
    void aRealCompileErrorInTheSharedBaseBlocksEveryBranchAndTheJoin() throws IOException {
        run();
        byte[] stateBefore = Files.readAllBytes(cacheDir.resolve("state.json"));
        Path leftClass = cache.artifactDir("left").resolve(CLASS_NAMES.get("left"));
        byte[] leftBefore = Files.readAllBytes(leftClass);

        write(sourceFileOf("base"), "package base; public class Base { this is not valid java }");
        ExecutionSummary summary = run();

        assertFalse(summary.succeeded());
        assertEquals(List.of("base"), summary.failed());
        assertEquals(List.of("left", "right", "top"), summary.blocked());

        TargetOutcome failure = summary.outcomeFor("base").orElseThrow();
        assertEquals(BuildResult.Outcome.COMPILATION_FAILED, failure.result().outcome());
        assertTrue(failure.result().compilation().output().contains("Base.java"), failure.result().compilation().output());

        // The branches were never compiled against the stale base, and nothing on disk moved.
        assertEquals(TaskState.BLOCKED, summary.outcomeFor("left").orElseThrow().state());
        assertArrayEquals(leftBefore, Files.readAllBytes(leftClass));
        assertArrayEquals(stateBefore, Files.readAllBytes(cacheDir.resolve("state.json")));
        assertFalse(Files.exists(cacheDir.resolve("staging/left")));
    }
}
