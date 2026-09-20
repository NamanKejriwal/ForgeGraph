package com.forgegraph.engine;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.forgegraph.cache.ArtifactCache;
import com.forgegraph.cache.BuildState;
import com.forgegraph.cache.CacheLookup;
import com.forgegraph.cache.StateStore;
import com.forgegraph.cache.TargetRecord;
import com.forgegraph.compile.CompileResult;
import com.forgegraph.compile.TargetCompiler;
import com.forgegraph.exec.TaskState;
import com.forgegraph.graph.DependencyGraph;
import com.forgegraph.plan.BuildPlan;
import com.forgegraph.plan.Decision;
import com.forgegraph.plan.IncrementalPlanner;
import com.forgegraph.plan.PlanAction;
import com.forgegraph.plan.Reason;
import com.forgegraph.scan.SourceFile;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * The scheduler driving real builds: plans made by the real planner, carried out by a real {@link TargetBuilder}
 * over a fake compiler, so every failure and ordering case can be produced on demand.
 */
@Timeout(value = 60, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class PlanExecutorTest {

    private static final String STAMP = ".forgegraph-fingerprint";

    @TempDir
    Path root;

    Path cacheDir;
    ArtifactCache cache;
    StateStore store;

    /** cli -> service -> model -> core, plus a diamond top -> {left, right} -> base. */
    static final DependencyGraph GRAPH = new DependencyGraph(Map.ofEntries(
            Map.entry("core", List.of()),
            Map.entry("model", List.of("core")),
            Map.entry("service", List.of("model")),
            Map.entry("cli", List.of("service")),
            Map.entry("base", List.of()),
            Map.entry("left", List.of("base")),
            Map.entry("right", List.of("base")),
            Map.entry("top", List.of("left", "right"))));

    @BeforeEach
    void setUp() {
        cacheDir = root.resolve(".forgegraph");
        cache = new ArtifactCache(cacheDir);
        store = new StateStore(cacheDir);
    }

    // ---- building plans and running them ----

    /** A plan over {@link #GRAPH} where the named targets miss the cache and everything else is a hit. */
    private static BuildPlan planWith(String version, Map<String, CacheLookup> lookups) {
        Map<String, String> fingerprints = new HashMap<>();
        GRAPH.targets().forEach(target -> fingerprints.put(target, version + "-" + target));
        return IncrementalPlanner.plan(GRAPH, fingerprints, lookups);
    }

    private static Map<String, CacheLookup> lookups(CacheLookup fallback, Object... targetAndLookup) {
        Map<String, CacheLookup> lookups = new HashMap<>();
        GRAPH.targets().forEach(target -> lookups.put(target, fallback));
        for (int i = 0; i < targetAndLookup.length; i += 2) {
            lookups.put((String) targetAndLookup[i], (CacheLookup) targetAndLookup[i + 1]);
        }
        return lookups;
    }

    private SourceFile source(String target, String content) throws IOException {
        Path file = root.resolve(target).resolve("src/S0.java");
        Files.createDirectories(file.getParent());
        Files.writeString(file, content);
        return new SourceFile(target + "/src/S0.java", file);
    }

    /** One single-source task per BUILD decision in the plan. */
    private Map<String, BuildTask> tasksFor(BuildPlan plan) throws IOException {
        Map<String, BuildTask> tasks = new TreeMap<>();
        for (Decision decision : plan.decisions()) {
            if (decision.action() == PlanAction.BUILD) {
                tasks.put(decision.target(),
                        new BuildTask(decision, List.of(source(decision.target(), "class " + decision.target() + " {}")), List.of()));
            }
        }
        return tasks;
    }

    private ExecutionSummary execute(BuildPlan plan, TargetCompiler compiler, int concurrency) throws IOException {
        TargetBuilder builder = new TargetBuilder(GRAPH, cache, store, compiler);
        return new PlanExecutor(GRAPH, builder, concurrency).execute(plan, tasksFor(plan));
    }

    /** A full successful run of everything, so later runs have previous artifacts to protect. */
    private ExecutionSummary buildEverything(String version) throws IOException {
        return execute(planWith(version, lookups(CacheLookup.NO_ENTRY)), FakeCompiler.succeeding(), 4);
    }

    private static Map<String, TaskState> states(ExecutionSummary summary) {
        Map<String, TaskState> states = new TreeMap<>();
        summary.outcomes().forEach(outcome -> states.put(outcome.target(), outcome.state()));
        return states;
    }

    private static Map<String, String> snapshot(Path dir) throws IOException {
        Map<String, String> files = new TreeMap<>();
        try (Stream<Path> walk = Files.walk(dir)) {
            for (Path path : (Iterable<Path>) walk::iterator) {
                if (Files.isRegularFile(path)) {
                    files.put(dir.relativize(path).toString().replace('\\', '/'), Files.readString(path));
                }
            }
        }
        return files;
    }

    private Map<String, Map<String, String>> allArtifacts() throws IOException {
        Map<String, Map<String, String>> artifacts = new TreeMap<>();
        for (String target : GRAPH.targets()) {
            if (Files.isDirectory(cache.artifactDir(target))) {
                artifacts.put(target, snapshot(cache.artifactDir(target)));
            }
        }
        return artifacts;
    }

    private List<String> stagingLeftovers() throws IOException {
        Path staging = cacheDir.resolve("staging");
        if (!Files.isDirectory(staging)) {
            return List.of();
        }
        try (Stream<Path> entries = Files.list(staging)) {
            return entries.map(path -> path.getFileName().toString()).sorted().toList();
        }
    }

    // ---- the whole plan is carried out ----

    @Test
    void aFirstBuildRunsEveryTargetAndRecordsThemAll() throws IOException {
        ExecutionSummary summary = buildEverything("v1");

        assertTrue(summary.succeeded());
        assertEquals(new TreeSet<>(GRAPH.targets()), new TreeSet<>(summary.built()));
        assertEquals(List.of(), summary.skipped());
        assertEquals(8, store.load().records().size());
        for (String target : GRAPH.targets()) {
            assertEquals(CacheLookup.HIT, cache.lookup(store.load(), target, "v1-" + target));
        }
        assertEquals(List.of(), stagingLeftovers());
    }

    @Test
    void everyTargetInThePlanAppearsInTheSummaryExactlyOnceInPlanOrder() throws IOException {
        BuildPlan plan = planWith("v1", lookups(CacheLookup.HIT, "model", CacheLookup.FINGERPRINT_MISMATCH));

        ExecutionSummary summary = execute(plan, FakeCompiler.succeeding(), 4);

        assertEquals(
                plan.decisions().stream().map(Decision::target).toList(),
                summary.outcomes().stream().map(TargetOutcome::target).toList());
    }

    // ---- mixed BUILD and SKIP ----

    @Test
    void aMixedPlanBuildsOnlyWhatIsStaleAndLeavesTheCachedArtifactsAlone() throws IOException {
        buildEverything("v1");
        Map<String, String> coreBefore = snapshot(cache.artifactDir("core"));
        FakeCompiler compiler = FakeCompiler.succeeding();

        // model changed: model, service and cli rebuild; core and the whole diamond stay cached.
        BuildPlan plan = planWith("v2", lookups(CacheLookup.HIT,
                "model", CacheLookup.FINGERPRINT_MISMATCH,
                "service", CacheLookup.FINGERPRINT_MISMATCH,
                "cli", CacheLookup.FINGERPRINT_MISMATCH));
        ExecutionSummary summary = execute(plan, compiler, 4);

        assertTrue(summary.succeeded());
        assertEquals(List.of("model", "service", "cli"), summary.built());
        assertEquals(List.of("base", "core", "left", "right", "top"), new ArrayList<>(new TreeSet<>(summary.skipped())));
        assertEquals(3, compiler.requests().size(), "only the stale targets may be compiled");
        assertEquals(coreBefore, snapshot(cache.artifactDir("core")));
    }

    @Test
    void aSkippedDependencyPutsNoConstraintOnTheSchedule() throws IOException {
        buildEverything("v1");
        // core is a cache hit, so model must be free to start immediately rather than waiting for anything.
        Map<String, Set<String>> finishedWhenStarted = new ConcurrentHashMap<>();
        Set<String> finished = ConcurrentHashMap.newKeySet();
        FakeCompiler compiler = FakeCompiler.succeedingAfter(target -> {
            finishedWhenStarted.put(target, Set.copyOf(finished));
            finished.add(target);
        });

        BuildPlan plan = planWith("v2", lookups(CacheLookup.HIT, "model", CacheLookup.FINGERPRINT_MISMATCH,
                "service", CacheLookup.FINGERPRINT_MISMATCH, "cli", CacheLookup.FINGERPRINT_MISMATCH));
        ExecutionSummary summary = execute(plan, compiler, 4);

        assertTrue(summary.succeeded());
        assertEquals(Set.of(), finishedWhenStarted.get("model"), "model waited for a skipped dependency");
        assertEquals(Set.of("model"), finishedWhenStarted.get("service"));
    }

    @Test
    void schedulingFollowsTheGraphEvenWhenTheDecisionNamesNoCauses() throws IOException {
        // Both core and model are rebuilt for reasons of their own, so model's decision lists no causes at all;
        // the ordering must still come from the graph.
        BuildPlan plan = planWith("v1", lookups(CacheLookup.HIT,
                "core", CacheLookup.NO_ENTRY, "model", CacheLookup.NO_ENTRY));
        assertEquals(Reason.NO_PREVIOUS_BUILD, plan.decisionFor("model").orElseThrow().reason());
        assertEquals(List.of(), plan.decisionFor("model").orElseThrow().causes(), "the trap this test guards");

        Map<String, Set<String>> finishedWhenStarted = new ConcurrentHashMap<>();
        Set<String> finished = ConcurrentHashMap.newKeySet();
        FakeCompiler compiler = FakeCompiler.succeedingAfter(target -> {
            finishedWhenStarted.put(target, Set.copyOf(finished));
            finished.add(target);
        });

        ExecutionSummary summary = execute(plan, compiler, 4);

        assertTrue(summary.succeeded());
        assertEquals(Set.of("core"), finishedWhenStarted.get("model"), "model must still wait for core");
    }

    // ---- the failure case that matters most ----

    @Test
    void aFailedTargetBlocksItsDependentsEvenThoughTheirOldArtifactsAreStillThere() throws IOException {
        buildEverything("v1");
        Map<String, Map<String, String>> before = allArtifacts();
        byte[] stateBefore = Files.readAllBytes(cacheDir.resolve("state.json"));
        // Every artifact directory from v1 is still on disk, so nothing here is missing; only the run fails.
        assertTrue(Files.isDirectory(cache.artifactDir("model")));

        FakeCompiler compiler = FakeCompiler.failingFor("core");
        ExecutionSummary summary = execute(planWith("v2", lookups(CacheLookup.FINGERPRINT_MISMATCH)), compiler, 4);

        assertEquals(TaskState.FAILED, states(summary).get("core"));
        assertEquals(TaskState.BLOCKED, states(summary).get("model"));
        assertEquals(TaskState.BLOCKED, states(summary).get("service"));
        assertEquals(TaskState.BLOCKED, states(summary).get("cli"));
        assertEquals(List.of("core"), summary.outcomeFor("model").orElseThrow().blockedBy());
        assertEquals(List.of("model"), summary.outcomeFor("service").orElseThrow().blockedBy());

        // Nothing downstream was even attempted, so no stale artifact could have been compiled against.
        Set<String> compiled = new TreeSet<>();
        compiler.requests().forEach(request -> compiled.add(FakeCompiler.targetOf(request)));
        assertEquals(Set.of("core", "base", "left", "right", "top"), compiled);
        assertFalse(compiled.contains("model"));

        Map<String, Map<String, String>> after = allArtifacts();
        for (String target : List.of("core", "model", "service", "cli")) {
            assertEquals(before.get(target), after.get(target), target + "'s previous artifact must survive");
        }
        for (String target : List.of("base", "left", "right", "top")) {
            assertEquals("v2-" + target, after.get(target).get(STAMP),
                    target + " is independent of the failure and must still have been rebuilt");
        }
        assertEquals(List.of(), stagingLeftovers());
        // Only the diamond, which is independent of core, advanced to v2.
        BuildState state = store.load();
        assertEquals("v1-core", state.get("core").orElseThrow().fingerprint());
        assertEquals("v1-model", state.get("model").orElseThrow().fingerprint());
        assertEquals("v2-top", state.get("top").orElseThrow().fingerprint());
        assertFalse(Arrays.equals(stateBefore, Files.readAllBytes(cacheDir.resolve("state.json"))));
    }

    @Test
    void independentBranchesFinishWhileAnotherBranchIsBlocked() throws IOException {
        FakeCompiler compiler = FakeCompiler.failingFor("core");

        ExecutionSummary summary = execute(planWith("v1", lookups(CacheLookup.NO_ENTRY)), compiler, 4);

        assertEquals(List.of("base", "left", "right", "top"), summary.built());
        assertEquals(List.of("core"), summary.failed());
        assertEquals(List.of("model", "service", "cli"), summary.blocked());
        assertFalse(summary.succeeded());
    }

    @Test
    void severalFailuresBlockASharedDependentWhichNamesBoth() throws IOException {
        FakeCompiler compiler = FakeCompiler.failingFor("left", "right");

        ExecutionSummary summary = execute(planWith("v1", lookups(CacheLookup.NO_ENTRY)), compiler, 4);

        assertEquals(List.of("left", "right"), summary.failed());
        assertEquals(List.of("top"), summary.blocked());
        assertEquals(List.of("left", "right"), summary.outcomeFor("top").orElseThrow().blockedBy());
    }

    @Test
    void aFailedTargetKeepsItsCompilerOutputAndABlockedOneHasNoResult() throws IOException {
        ExecutionSummary summary = execute(
                planWith("v1", lookups(CacheLookup.NO_ENTRY)), FakeCompiler.failingFor("core"), 4);

        TargetOutcome failed = summary.outcomeFor("core").orElseThrow();
        assertEquals(BuildResult.Outcome.COMPILATION_FAILED, failed.result().outcome());
        assertTrue(failed.result().compilation().output().contains("simulated failure"));
        assertNull(failed.error());

        TargetOutcome blocked = summary.outcomeFor("model").orElseThrow();
        assertNull(blocked.result(), "a target that never ran has no build result");
    }

    @Test
    void blockedTargetsAreNeverStagedAndGetNoArtifact() throws IOException {
        ExecutionSummary summary = execute(
                planWith("v1", lookups(CacheLookup.NO_ENTRY)), FakeCompiler.failingFor("core"), 4);

        assertEquals(List.of("model", "service", "cli"), summary.blocked());
        for (String target : List.of("core", "model", "service", "cli")) {
            assertFalse(Files.exists(cache.artifactDir(target)), target + " must have no artifact");
            assertFalse(store.load().records().containsKey(target), target + " must not be recorded");
        }
        assertEquals(List.of(), stagingLeftovers());
    }

    @Test
    void aBuilderThatThrowsIsAFailureThatBlocksDependentsAndKeepsItsCause() throws IOException {
        RuntimeException boom = new IllegalStateException("disk on fire");
        TargetCompiler exploding = request -> {
            if (FakeCompiler.targetOf(request).equals("core")) {
                throw boom;
            }
            return FakeCompiler.succeeding().compile(request);
        };

        ExecutionSummary summary = execute(planWith("v1", lookups(CacheLookup.NO_ENTRY)), exploding, 4);

        assertEquals(List.of("core"), summary.failed());
        assertEquals(List.of("model", "service", "cli"), summary.blocked());
        assertEquals(boom, summary.outcomeFor("core").orElseThrow().error());
        assertNull(summary.outcomeFor("core").orElseThrow().result());
        assertEquals(List.of("base", "left", "right", "top"), summary.built());
    }

    // ---- concurrency ----

    @Test
    void independentTargetsCompileConcurrentlyAndEachExactlyOnce() throws IOException {
        AtomicInteger running = new AtomicInteger();
        AtomicInteger peak = new AtomicInteger();
        Map<String, AtomicInteger> compiles = new ConcurrentHashMap<>();
        FakeCompiler compiler = FakeCompiler.succeedingAfter(target -> {
            compiles.computeIfAbsent(target, key -> new AtomicInteger()).incrementAndGet();
            peak.accumulateAndGet(running.incrementAndGet(), Math::max);
            try {
                Thread.sleep(30); // long enough for the other ready target to join in
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            running.decrementAndGet();
        });

        ExecutionSummary summary = execute(planWith("v1", lookups(CacheLookup.NO_ENTRY)), compiler, 4);

        assertTrue(summary.succeeded());
        assertTrue(peak.get() > 1, "independent targets must have overlapped, but the peak was " + peak.get());
        GRAPH.targets().forEach(target -> assertEquals(1, compiles.get(target).get(), target));
    }

    @Test
    void concurrencyNeverExceedsTheConfiguredBound() throws IOException {
        AtomicInteger running = new AtomicInteger();
        AtomicInteger peak = new AtomicInteger();
        FakeCompiler compiler = FakeCompiler.succeedingAfter(target -> {
            peak.accumulateAndGet(running.incrementAndGet(), Math::max);
            try {
                Thread.sleep(10);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            running.decrementAndGet();
        });

        execute(planWith("v1", lookups(CacheLookup.NO_ENTRY)), compiler, 2);

        assertTrue(peak.get() <= 2, "the bound was 2 but " + peak.get() + " compiles overlapped");
    }

    @Test
    void manyTargetsCompilingAtOnceDoNotCorruptTheStateFile() throws IOException {
        // Sixteen independent targets on eight threads: every builder does its own read-modify-write of state.json.
        Map<String, List<String>> edges = new TreeMap<>();
        List<String> targets = new ArrayList<>();
        for (int i = 0; i < 16; i++) {
            String target = "t" + String.format("%02d", i);
            targets.add(target);
            edges.put(target, List.of());
        }
        DependencyGraph graph = new DependencyGraph(edges);
        Map<String, String> fingerprints = new HashMap<>();
        Map<String, CacheLookup> lookups = new HashMap<>();
        targets.forEach(target -> {
            fingerprints.put(target, "fp-" + target);
            lookups.put(target, CacheLookup.NO_ENTRY);
        });
        BuildPlan plan = IncrementalPlanner.plan(graph, fingerprints, lookups);
        Map<String, BuildTask> tasks = new TreeMap<>();
        for (Decision decision : plan.decisions()) {
            tasks.put(decision.target(),
                    new BuildTask(decision, List.of(source(decision.target(), "class X {}")), List.of()));
        }
        TargetBuilder builder = new TargetBuilder(graph, cache, store, FakeCompiler.succeeding());

        ExecutionSummary summary = new PlanExecutor(graph, builder, 8).execute(plan, tasks);

        assertTrue(summary.succeeded());
        BuildState state = store.load();
        assertEquals(new TreeSet<>(targets), new TreeSet<>(state.records().keySet()), "no record may be lost");
        targets.forEach(target -> assertEquals(CacheLookup.HIT, cache.lookup(state, target, "fp-" + target)));
    }

    @Test
    void repeatedRunsUnderConcurrencyGiveTheSameSummary() throws IOException {
        Map<String, TaskState> expected = null;
        for (int repeat = 0; repeat < 12; repeat++) {
            deleteCache();
            ExecutionSummary summary = execute(
                    planWith("v1", lookups(CacheLookup.NO_ENTRY)), FakeCompiler.failingFor("core", "left"), 8);
            if (expected == null) {
                expected = states(summary);
            }
            assertEquals(expected, states(summary), "run " + repeat);
        }
        assertEquals(TaskState.FAILED, expected.get("core"));
        assertEquals(TaskState.BLOCKED, expected.get("top"));
    }

    @Test
    void aSequentialRunAndAParallelRunAgreeOnEverything() throws IOException {
        ExecutionSummary parallel = execute(
                planWith("v1", lookups(CacheLookup.NO_ENTRY)), FakeCompiler.failingFor("model"), 8);
        Map<String, Map<String, String>> parallelArtifacts = allArtifacts();
        deleteCache();

        ExecutionSummary sequential = execute(
                planWith("v1", lookups(CacheLookup.NO_ENTRY)), FakeCompiler.failingFor("model"), 1);

        assertEquals(states(parallel), states(sequential));
        assertEquals(parallel.built(), sequential.built());
        assertEquals(parallel.blocked(), sequential.blocked());
        assertEquals(parallelArtifacts, allArtifacts());
    }

    private void deleteCache() throws IOException {
        if (!Files.exists(cacheDir)) {
            return;
        }
        try (Stream<Path> walk = Files.walk(cacheDir)) {
            for (Path path : (Iterable<Path>) walk.sorted(Comparator.reverseOrder())::iterator) {
                Files.delete(path);
            }
        }
    }

    // ---- invalid input ----

    @Test
    void theTasksMustCoverExactlyTheBuildTargets() throws IOException {
        // "top" has no dependents, so it is the only BUILD target in this plan.
        BuildPlan plan = planWith("v1", lookups(CacheLookup.HIT, "top", CacheLookup.NO_ENTRY));
        assertEquals(List.of("top"), plan.targetsToBuild());
        TargetBuilder builder = new TargetBuilder(GRAPH, cache, store, FakeCompiler.succeeding());
        PlanExecutor executor = new PlanExecutor(GRAPH, builder, 2);

        IllegalArgumentException missing = assertThrows(IllegalArgumentException.class,
                () -> executor.execute(plan, Map.of()));
        assertTrue(missing.getMessage().contains("missing: [top]"), missing.getMessage());

        Map<String, BuildTask> extra = new LinkedHashMap<>(tasksFor(plan));
        extra.put("model", new BuildTask(
                new Decision("model", PlanAction.BUILD, Reason.NO_PREVIOUS_BUILD, "x", List.of()),
                List.of(source("model", "class M {}")), List.of()));
        IllegalArgumentException unexpected = assertThrows(IllegalArgumentException.class,
                () -> executor.execute(plan, extra));
        assertTrue(unexpected.getMessage().contains("not in the plan as BUILD: [model]"), unexpected.getMessage());
    }

    @Test
    void aTaskCarryingADifferentDecisionIsRejected() throws IOException {
        BuildPlan plan = planWith("v1", lookups(CacheLookup.HIT, "top", CacheLookup.NO_ENTRY));
        TargetBuilder builder = new TargetBuilder(GRAPH, cache, store, FakeCompiler.succeeding());
        Map<String, BuildTask> tasks = Map.of("top", new BuildTask(
                new Decision("top", PlanAction.BUILD, Reason.NO_PREVIOUS_BUILD, "a-different-fingerprint", List.of()),
                List.of(source("top", "class T {}")), List.of()));

        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> new PlanExecutor(GRAPH, builder, 2).execute(plan, tasks));

        assertTrue(e.getMessage().contains("different decision"), e.getMessage());
    }

    @Test
    void aPlanWithNothingToBuildRunsNothing() throws IOException {
        buildEverything("v1");
        FakeCompiler compiler = FakeCompiler.succeeding();

        ExecutionSummary summary = execute(planWith("v1", lookups(CacheLookup.HIT)), compiler, 4);

        assertTrue(summary.succeeded());
        assertEquals(List.of(), summary.built());
        assertEquals(8, summary.skipped().size());
        assertEquals(List.of(), compiler.requests());
    }

    // ---- the summary model ----

    @Test
    void theSummaryRejectsInconsistentOutcomes() {
        BuildResult built = new BuildResult("a", BuildResult.Outcome.BUILT,
                new TargetRecord("a", "f", "artifacts/a", TargetRecord.Status.SUCCESS),
                "ok", new CompileResult(0, "", List.of()));

        assertThrows(IllegalArgumentException.class,
                () -> new TargetOutcome("a", TaskState.SUCCESS, null, List.of(), null));
        assertThrows(IllegalArgumentException.class,
                () -> new TargetOutcome("a", TaskState.BLOCKED, null, List.of(), null));
        assertThrows(IllegalArgumentException.class,
                () -> new TargetOutcome("a", TaskState.SKIPPED, built, List.of(), null));
        assertThrows(IllegalArgumentException.class,
                () -> new TargetOutcome("a", TaskState.FAILED, null, List.of("b"), null));
        assertThrows(IllegalArgumentException.class, () -> new ExecutionSummary(List.of(
                new TargetOutcome("a", TaskState.SKIPPED, null, List.of(), null),
                new TargetOutcome("a", TaskState.SKIPPED, null, List.of(), null))));
        assertNotNull(new TargetOutcome("a", TaskState.SUCCESS, built, List.of(), null));
    }
}
