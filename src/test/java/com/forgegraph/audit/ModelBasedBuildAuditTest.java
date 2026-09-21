package com.forgegraph.audit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.forgegraph.cache.BuildState;
import com.forgegraph.cache.StateStore;
import com.forgegraph.compile.CompileResult;
import com.forgegraph.engine.BuildEngine;
import com.forgegraph.engine.CacheStatus;
import com.forgegraph.engine.FakeCompiler;
import com.forgegraph.engine.RunResult;
import com.forgegraph.engine.TestProject;
import com.forgegraph.exec.TaskState;
import com.forgegraph.explain.TargetReport;
import com.forgegraph.graph.DependencyGraph;
import com.forgegraph.graph.TopologicalSorter;
import com.forgegraph.plan.Decision;
import com.forgegraph.plan.PlanAction;
import com.forgegraph.plan.Reason;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * Drives the real build system through thousands of random operations on random dependency graphs, and checks every
 * single build against a small, independent model of what it must do.
 *
 * <p>The model knows nothing about hashing or the planner. It tracks, per target, an abstract <i>identity</i>
 * (the source version plus the identities of the dependencies) and what the build state and the artifact on disk
 * claim to have been built from. From that alone it derives which targets must be rebuilt, which must be blocked,
 * and why. Operations include ones that leave stale, missing, tampered or corrupt state behind, and edits that are
 * later reverted, which is exactly how a fingerprint can come to match an artifact it does not belong to.
 */
@Timeout(value = 300, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class ModelBasedBuildAuditTest {

    private static final int SCENARIOS = 150;
    private static final int OPERATIONS_PER_SCENARIO = 16;

    @TempDir
    Path base;

    // =====================================================================================================
    // The model
    // =====================================================================================================

    /** What the build system is supposed to be doing, in the simplest terms that still decide the outcome. */
    private static final class Model {
        final DependencyGraph graph;
        final List<String> order;
        final Map<String, List<Integer>> versionHistory = new TreeMap<>();
        final Map<String, Integer> version = new TreeMap<>();
        /** What the state file says each target was last built from; null means no record. */
        final Map<String, String> recorded = new TreeMap<>();
        /** What the artifact on disk was built from; null means no artifact, "TAMPERED" means a bad stamp. */
        final Map<String, String> artifact = new TreeMap<>();
        private final Map<String, Integer> interned = new HashMap<>();

        Model(DependencyGraph graph) {
            this.graph = graph;
            this.order = TopologicalSorter.sort(graph);
            for (String target : graph.targets()) {
                version.put(target, 0);
                versionHistory.put(target, new ArrayList<>(List.of(0)));
                recorded.put(target, null);
                artifact.put(target, null);
            }
        }

        /** Two targets have the same identity exactly when they must have the same fingerprint. */
        String identity(String target) {
            StringBuilder key = new StringBuilder(target).append('#').append(version.get(target)).append('[');
            for (String dependency : graph.dependenciesOf(target)) {
                key.append(interned.computeIfAbsent(identity(dependency), k -> interned.size())).append(',');
            }
            return key.append(']').toString();
        }

        boolean isHit(String target) {
            String current = identity(target);
            return current.equals(recorded.get(target)) && current.equals(artifact.get(target));
        }

        /** Every target that must be built: those that are not hits, and everything that depends on one. */
        Set<String> toBuild() {
            Set<String> result = new TreeSet<>();
            for (String target : graph.targets()) {
                if (!isHit(target)) {
                    result.add(target);
                    result.addAll(graph.transitiveDependentsOf(target));
                }
            }
            return result;
        }

        Reason expectedReason(String target, Set<String> toBuild) {
            String current = identity(target);
            if (!toBuild.contains(target)) {
                return Reason.CACHE_HIT;
            }
            if (recorded.get(target) == null) {
                return Reason.NO_PREVIOUS_BUILD;
            }
            if (current.equals(recorded.get(target)) && !current.equals(artifact.get(target))) {
                return Reason.ARTIFACT_MISSING;
            }
            if (graph.dependenciesOf(target).stream().anyMatch(toBuild::contains)) {
                return Reason.DEPENDENCY_REBUILT;
            }
            return Reason.FINGERPRINT_CHANGED;
        }
    }

    // =====================================================================================================
    // The system under test, driven with the same operations
    // =====================================================================================================

    private static final class Scenario {
        final Path root;
        final Model model;
        final TestProject project;
        final Random random;
        final String label;
        int runs;

        Scenario(Path root, DependencyGraph graph, Map<String, List<String>> edges, Random random, String label) {
            this.root = root;
            this.model = new Model(graph);
            this.random = random;
            this.label = label;
            String[] spec = new String[edges.size() * 2];
            int i = 0;
            for (Map.Entry<String, List<String>> entry : edges.entrySet()) {
                spec[i++] = entry.getKey();
                spec[i++] = String.join(",", entry.getValue());
            }
            this.project = new TestProject(root).targets(spec);
            for (String target : graph.targets()) {
                writeSource(target);
            }
        }

        Path cache() {
            return root.resolve(".forgegraph");
        }

        void writeSource(String target) {
            project.edit(target, "class " + target + " { int v" + model.version.get(target) + "; }");
        }
    }

    private static DependencyGraph randomGraph(Random random, Map<String, List<String>> edgesOut) {
        int size = 3 + random.nextInt(7);
        List<String> names = new ArrayList<>();
        for (int i = 0; i < size; i++) {
            names.add("t" + i);
        }
        for (int i = 0; i < size; i++) {
            List<String> deps = new ArrayList<>();
            for (int j = 0; j < i; j++) {
                if (random.nextInt(100) < 35) {
                    deps.add(names.get(j));
                }
            }
            edgesOut.put(names.get(i), deps);
        }
        return new DependencyGraph(edgesOut);
    }

    @Test
    void everyBuildOfEveryRandomScenarioMatchesTheModel() throws IOException {
        int builds = 0;
        int blockedSeen = 0;
        int failedSeen = 0;
        int skippedSeen = 0;
        int revertedHits = 0;
        for (int seed = 0; seed < SCENARIOS; seed++) {
            Random random = new Random(seed * 7919L + 13);
            Map<String, List<String>> edges = new TreeMap<>();
            DependencyGraph graph = randomGraph(random, edges);
            Path root = Files.createDirectories(base.resolve("scenario" + seed));
            Scenario scenario = new Scenario(root, graph, edges, random, "seed " + seed);

            for (int step = 0; step < OPERATIONS_PER_SCENARIO; step++) {
                String where = scenario.label + ", step " + step;
                int roll = random.nextInt(100);
                if (roll < 45) {
                    RunOutcome outcome = performRun(scenario, where);
                    builds++;
                    blockedSeen += outcome.blocked;
                    failedSeen += outcome.failed;
                    skippedSeen += outcome.skipped;
                } else if (roll < 62) {
                    edit(scenario);
                } else if (roll < 72) {
                    if (revert(scenario)) {
                        revertedHits++;
                    }
                } else if (roll < 79) {
                    deleteArtifact(scenario);
                } else if (roll < 85) {
                    tamperStamp(scenario);
                } else if (roll < 90) {
                    corruptState(scenario);
                } else if (roll < 94) {
                    deleteStateFile(scenario);
                } else if (roll < 97) {
                    new BuildEngine(root, FakeCompiler.succeeding(), 2).clean();
                    scenario.model.recorded.replaceAll((k, v) -> null);
                    scenario.model.artifact.replaceAll((k, v) -> null);
                } else {
                    // a full build with nothing failing, then the state must be perfect
                    performRun(scenario, where + " (clean pass)", Set.of());
                }
            }
            // whatever happened, one final build without failures ends with everything cached and consistent
            RunOutcome last = performRun(scenario, scenario.label + ", final", Set.of());
            assertEquals(0, last.failed + last.blocked, scenario.label);
            RunOutcome idle = performRun(scenario, scenario.label + ", idle", Set.of());
            assertEquals(graph.targets().size(), idle.skipped, scenario.label + ": a second build must skip everything");
        }

        // The random scenarios must actually have exercised the interesting paths.
        assertTrue(builds > SCENARIOS * 4, "builds: " + builds);
        assertTrue(failedSeen > 50, "failures: " + failedSeen);
        assertTrue(blockedSeen > 50, "blocked: " + blockedSeen);
        assertTrue(skippedSeen > 500, "skips: " + skippedSeen);
        assertTrue(revertedHits > 20, "reverts: " + revertedHits);
    }

    // ---- operations ----

    private static void edit(Scenario s) {
        String target = pick(s);
        int next = s.model.versionHistory.get(target).stream().mapToInt(Integer::intValue).max().orElse(0) + 1;
        s.model.version.put(target, next);
        s.model.versionHistory.get(target).add(next);
        s.writeSource(target);
    }

    /** Puts a target's source back to a version it has had before: the way a stale artifact comes to match again. */
    private static boolean revert(Scenario s) {
        String target = pick(s);
        List<Integer> history = s.model.versionHistory.get(target);
        int earlier = history.get(s.random.nextInt(history.size()));
        boolean changed = earlier != s.model.version.get(target);
        s.model.version.put(target, earlier);
        s.writeSource(target);
        return changed;
    }

    private static void deleteArtifact(Scenario s) throws IOException {
        String target = pick(s);
        Path dir = s.cache().resolve("artifacts").resolve(target);
        if (Files.isDirectory(dir)) {
            deleteTree(dir);
        }
        s.model.artifact.put(target, null);
    }

    private static void tamperStamp(Scenario s) throws IOException {
        String target = pick(s);
        Path stamp = s.cache().resolve("artifacts").resolve(target).resolve(".forgegraph-fingerprint");
        if (Files.isRegularFile(stamp)) {
            Files.writeString(stamp, "TAMPERED");
            s.model.artifact.put(target, "TAMPERED");
        }
    }

    private static void corruptState(Scenario s) throws IOException {
        Files.createDirectories(s.cache());
        Files.writeString(s.cache().resolve("state.json"), "corrupt {{{ " + s.random.nextInt());
        s.model.recorded.replaceAll((k, v) -> null);
    }

    private static void deleteStateFile(Scenario s) throws IOException {
        Files.deleteIfExists(s.cache().resolve("state.json"));
        s.model.recorded.replaceAll((k, v) -> null);
    }

    private static String pick(Scenario s) {
        List<String> targets = s.model.graph.targets();
        return targets.get(s.random.nextInt(targets.size()));
    }

    // ---- one build, checked against the model ----

    private record RunOutcome(int skipped, int failed, int blocked, int rebuilt) {
    }

    private RunOutcome performRun(Scenario s, String where) throws IOException {
        Set<String> failing = new TreeSet<>();
        if (s.random.nextInt(100) < 35) {
            for (String target : s.model.graph.targets()) {
                if (s.random.nextInt(100) < 30) {
                    failing.add(target);
                }
            }
        }
        return performRun(s, where, failing);
    }

    private RunOutcome performRun(Scenario s, String where, Set<String> failing) throws IOException {
        Model model = s.model;
        DependencyGraph graph = model.graph;

        // ---- what the model says must happen ----
        Set<String> toBuild = model.toBuild();
        Map<String, TaskState> expectedState = new TreeMap<>();
        for (String target : model.order) {
            if (!toBuild.contains(target)) {
                expectedState.put(target, TaskState.SKIPPED);
            } else if (graph.dependenciesOf(target).stream().anyMatch(d -> toBuild.contains(d)
                    && expectedState.get(d) != TaskState.SUCCESS)) {
                expectedState.put(target, TaskState.BLOCKED);
            } else {
                expectedState.put(target, failing.contains(target) ? TaskState.FAILED : TaskState.SUCCESS);
            }
        }

        // ---- what is on disk before, for the "failed builds change nothing" check ----
        Map<String, Map<String, String>> artifactsBefore = new TreeMap<>();
        for (String target : graph.targets()) {
            artifactsBefore.put(target, snapshot(s.cache().resolve("artifacts").resolve(target)));
        }
        BuildState stateBefore = new StateStore(s.cache()).load();

        // ---- run it, recording exactly when each compile started and ended ----
        List<String> events = Collections.synchronizedList(new ArrayList<>());
        Map<String, Integer> compiles = new ConcurrentHashMap<>();
        FakeCompiler compiler = FakeCompiler.of(request -> {
            String target = FakeCompiler.targetOf(request);
            events.add("start:" + target);
            compiles.merge(target, 1, Integer::sum);
            Thread.yield(); // let other workers interleave
            try {
                if (failing.contains(target)) {
                    Files.writeString(request.outputDir().resolve("Partial.class"), "half written");
                    return new CompileResult(1, "error in " + target, List.of("fake-javac"));
                }
                Files.writeString(request.outputDir().resolve("S.class"), "compiled: " + Files.readString(request.sources().get(0)));
                return new CompileResult(0, "", List.of("fake-javac"));
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            } finally {
                events.add("end:" + target);
            }
        });
        int concurrency = 1 + s.random.nextInt(8);
        BuildEngine engine = new BuildEngine(s.root, compiler, concurrency);
        String probe = pick(s);
        Decision explained = engine.planFor(probe).decisionFor(probe).orElseThrow();
        RunResult result = engine.run();
        s.runs++;

        // ---- outcomes ----
        Map<String, TaskState> actualState = new TreeMap<>();
        result.reports().forEach(r -> actualState.put(r.target(), r.state()));
        assertEquals(expectedState, actualState, where + ": every target's outcome (concurrency " + concurrency + ")");

        // ---- reasons: the planner's explanation must be the model's ----
        for (Decision decision : result.plan().decisions()) {
            assertEquals(model.expectedReason(decision.target(), toBuild), decision.reason(), where + ": reason for " + decision.target());
            assertEquals(toBuild.contains(decision.target()) ? PlanAction.BUILD : PlanAction.SKIP, decision.action(), where);
        }
        assertEquals(result.plan().decisionFor(probe).orElseThrow(), explained,
                where + ": 'explain' must describe exactly what the build then does with " + probe);

        // ---- each compiled target was compiled exactly once, and only targets that could run were ----
        Set<String> shouldCompile = new TreeSet<>();
        expectedState.forEach((t, st) -> {
            if (st == TaskState.SUCCESS || st == TaskState.FAILED) {
                shouldCompile.add(t);
            }
        });
        assertEquals(shouldCompile, new TreeSet<>(compiles.keySet()), where + ": which targets were compiled");
        compiles.forEach((t, n) -> assertEquals(1, n, where + ": " + t + " compiled more than once"));

        // ---- ordering: no target starts before the dependencies that were built have finished ----
        for (String target : shouldCompile) {
            int start = events.indexOf("start:" + target);
            for (String dependency : graph.transitiveDependenciesOf(target)) {
                if (expectedState.get(dependency) == TaskState.SUCCESS) {
                    assertTrue(events.indexOf("end:" + dependency) < start,
                            where + ": " + target + " started before its dependency " + dependency + " finished; " + events);
                } else {
                    assertTrue(expectedState.get(dependency) == TaskState.SKIPPED,
                            where + ": " + target + " ran although its dependency " + dependency + " was " + expectedState.get(dependency));
                }
            }
        }

        // ---- the model catches up with what the build recorded ----
        expectedState.forEach((target, st) -> {
            if (st == TaskState.SUCCESS) {
                String identity = model.identity(target);
                model.recorded.put(target, identity);
                model.artifact.put(target, identity);
            }
        });

        // ---- disk: failed and blocked targets changed nothing; nothing half-built is left ----
        BuildState stateAfter = new StateStore(s.cache()).load();
        for (String target : graph.targets()) {
            TaskState st = expectedState.get(target);
            if (st == TaskState.FAILED || st == TaskState.BLOCKED) {
                assertEquals(artifactsBefore.get(target), snapshot(s.cache().resolve("artifacts").resolve(target)),
                        where + ": " + st + " target " + target + " must keep its previous artifact untouched");
                assertEquals(stateBefore.get(target), stateAfter.get(target),
                        where + ": " + st + " target " + target + " must keep its previous record untouched");
            }
        }
        Path staging = s.cache().resolve("staging");
        if (Files.isDirectory(staging)) {
            try (Stream<Path> entries = Files.list(staging)) {
                assertEquals(List.of(), entries.map(p -> p.getFileName().toString()).toList(), where + ": staging must be empty");
            }
        }

        // ---- the state may claim SUCCESS only for artifacts that are really there and really match ----
        CacheStatus status = new BuildEngine(s.root, FakeCompiler.succeeding(), 1).status();
        for (CacheStatus.Target recordedTarget : status.targets()) {
            assertEquals("SUCCESS", recordedTarget.lastStatus(), where);
            TaskState st = expectedState.get(recordedTarget.name());
            if (st == TaskState.SUCCESS || st == TaskState.SKIPPED) {
                assertTrue(recordedTarget.artifactValid(), where + ": " + recordedTarget.name() + " is recorded but has no valid artifact");
            }
        }

        // ---- and a build that ended with everything fine is idempotent ----
        if (actualState.values().stream().allMatch(st -> st == TaskState.SUCCESS || st == TaskState.SKIPPED)) {
            FakeCompiler idle = FakeCompiler.succeeding();
            RunResult again = new BuildEngine(s.root, idle, 3).run();
            assertTrue(again.reports().stream().allMatch(r -> r.state() == TaskState.SKIPPED), where + ": not idempotent");
            assertEquals(List.of(), idle.requests(), where + ": an idle build must not compile");
        }

        int skipped = 0;
        int failedCount = 0;
        int blockedCount = 0;
        int rebuilt = 0;
        for (TaskState st : actualState.values()) {
            switch (st) {
                case SKIPPED -> skipped++;
                case FAILED -> failedCount++;
                case BLOCKED -> blockedCount++;
                case SUCCESS -> rebuilt++;
                default -> throw new AssertionError(st);
            }
        }
        return new RunOutcome(skipped, failedCount, blockedCount, rebuilt);
    }

    // ---- files ----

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

    private static void deleteTree(Path dir) throws IOException {
        try (Stream<Path> walk = Files.walk(dir)) {
            for (Path path : (Iterable<Path>) walk.sorted(Comparator.reverseOrder())::iterator) {
                Files.delete(path);
            }
        }
    }

    // ---- the checkers must themselves be able to fail ----

    @Test
    void theModelDisagreesWithABuildSystemThatIgnoresTheDependenciesOfAFailedTarget() {
        // Sanity check of the oracle: in a diamond where one branch fails, the join must be blocked, never skipped.
        DependencyGraph graph = new DependencyGraph(Map.of(
                "base", List.of(), "left", List.of("base"), "right", List.of("base"), "top", List.of("left", "right")));
        Model model = new Model(graph);

        Set<String> toBuild = model.toBuild();

        assertEquals(new TreeSet<>(graph.targets()), toBuild, "with nothing recorded everything must be built");
        assertEquals(Reason.NO_PREVIOUS_BUILD, model.expectedReason("top", toBuild));
        model.recorded.replaceAll((t, v) -> model.identity(t));
        model.artifact.replaceAll((t, v) -> model.identity(t));
        assertEquals(Set.of(), model.toBuild(), "everything recorded and present: nothing to build");
        model.version.put("base", 1);
        assertEquals(new TreeSet<>(graph.targets()), model.toBuild(), "a change at the base rebuilds the whole diamond");
        assertEquals(Reason.FINGERPRINT_CHANGED, model.expectedReason("base", model.toBuild()));
        assertEquals(Reason.DEPENDENCY_REBUILT, model.expectedReason("top", model.toBuild()));
        assertFalse(model.isHit("left"));
        Set<String> unused = new HashSet<>(model.toBuild());
        assertEquals(4, unused.size());
        assertTrue(model.artifact.values().stream().noneMatch(v -> v == null));
    }
}
