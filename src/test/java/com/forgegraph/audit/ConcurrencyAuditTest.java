package com.forgegraph.audit;

import static com.forgegraph.compile.Javac.write;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.forgegraph.cache.StateStore;
import com.forgegraph.compile.CompileResult;
import com.forgegraph.compile.JavacCompiler;
import com.forgegraph.engine.BuildEngine;
import com.forgegraph.engine.FakeCompiler;
import com.forgegraph.engine.RunResult;
import com.forgegraph.engine.TestProject;
import com.forgegraph.exec.TaskState;
import com.forgegraph.explain.TargetReport;
import com.forgegraph.graph.DependencyGraph;
import com.google.gson.JsonElement;
import com.google.gson.JsonParser;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.api.io.TempDir;

/**
 * Concurrency across the whole system rather than inside the scheduler: real compiles racing on shared cache and
 * state, and the guarantee that how many threads there are never changes what gets built.
 */
@Timeout(value = 240, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class ConcurrencyAuditTest {

    @TempDir
    Path base;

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

    private static Map<String, TaskState> states(RunResult result) {
        Map<String, TaskState> states = new TreeMap<>();
        result.reports().forEach(r -> states.put(r.target(), r.state()));
        return states;
    }

    // =====================================================================================================
    // Real javac, real parallelism
    // =====================================================================================================

    /** Eight independent leaves and a join that uses every one of them. */
    private static void wideProject(Path dir) throws IOException {
        StringBuilder json = new StringBuilder("{\"targets\": [");
        StringBuilder deps = new StringBuilder();
        StringBuilder sum = new StringBuilder("0");
        for (int i = 0; i < 8; i++) {
            json.append("{\"name\": \"leaf").append(i).append("\", \"sourceDirs\": [\"leaf").append(i).append("/src\"]},");
            deps.append(i == 0 ? "" : ", ").append("\"leaf").append(i).append("\"");
            sum.append(" + l").append(i).append(".L").append(i).append(".v()");
            write(dir.resolve("leaf" + i + "/src/l" + i + "/L" + i + ".java"),
                    "package l" + i + "; public class L" + i + " { public static int v() { return " + i + "; } }");
        }
        json.append("{\"name\": \"join\", \"sourceDirs\": [\"join/src\"], \"dependencies\": [").append(deps).append("]}]}");
        write(dir.resolve("build.json"), json.toString());
        write(dir.resolve("join/src/join/Join.java"),
                "package join; public class Join { public static int sum() { return " + sum + "; } }");
    }

    private static Object invokeStatic(Path project, List<String> targets, String className, String method) throws Exception {
        List<URL> urls = new ArrayList<>();
        for (String target : targets) {
            urls.add(project.resolve(".forgegraph/artifacts").resolve(target).toUri().toURL());
        }
        try (URLClassLoader loader = new URLClassLoader(urls.toArray(new URL[0]), ClassLoader.getPlatformClassLoader())) {
            return loader.loadClass(className).getMethod(method).invoke(null);
        }
    }

    @Test
    @EnabledIf("com.forgegraph.compile.Javac#isAvailable")
    void aWideRealBuildIsByteIdenticalWhetherSequentialOrParallelAndSkipsEverythingNextTime() throws Exception {
        Path sequential = Files.createDirectories(base.resolve("sequential"));
        Path parallel = Files.createDirectories(base.resolve("parallel"));
        wideProject(sequential);
        wideProject(parallel);

        RunResult one = new BuildEngine(sequential, new JavacCompiler(), 1).run();
        RunResult many = new BuildEngine(parallel, new JavacCompiler(), 8).run();

        assertTrue(one.succeeded() && many.succeeded(), one.reports() + "\n" + many.reports());
        assertEquals(one.reports(), many.reports(), "the same reports, however many threads compiled");
        List<String> all = new ArrayList<>(one.plan().targetsToBuild());
        for (String target : all) {
            assertEquals(snapshot(sequential.resolve(".forgegraph/artifacts").resolve(target)),
                    snapshot(parallel.resolve(".forgegraph/artifacts").resolve(target)), target + " must be byte-identical");
        }
        assertEquals(Files.readString(sequential.resolve(".forgegraph/state.json")),
                Files.readString(parallel.resolve(".forgegraph/state.json")), "and so must the recorded state");
        assertEquals(28, invokeStatic(parallel, all, "join.Join", "sum"), "every leaf really is on the join's classpath");

        for (Path project : List.of(sequential, parallel)) {
            RunResult again = new BuildEngine(project, new JavacCompiler(), 8).run();
            assertEquals(new TreeSet<>(all), new TreeSet<>(again.plan().targetsToSkip()));
            assertTrue(again.plan().targetsToBuild().isEmpty());
        }
    }

    /** A random DAG of real Java: target i returns i plus the value of every dependency, so a wrong classpath cannot go unnoticed. */
    private static Map<String, List<String>> writeRandomRealProject(Path dir, Random random, int size, Map<Integer, Integer> offsets)
            throws IOException {
        Map<String, List<String>> edges = new TreeMap<>();
        StringBuilder json = new StringBuilder("{\"targets\": [");
        for (int i = 0; i < size; i++) {
            List<String> deps = new ArrayList<>();
            for (int j = 0; j < i; j++) {
                if (random.nextInt(100) < 40) {
                    deps.add("t" + j);
                }
            }
            edges.put("t" + i, deps);
            json.append(i == 0 ? "" : ",").append("{\"name\": \"t").append(i).append("\", \"sourceDirs\": [\"t").append(i).append("/src\"]");
            if (!deps.isEmpty()) {
                json.append(", \"dependencies\": [\"").append(String.join("\", \"", deps)).append("\"]");
            }
            json.append("}");
            writeRandomClass(dir, i, deps, offsets.getOrDefault(i, 0));
        }
        write(dir.resolve("build.json"), json.append("]}").toString());
        return edges;
    }

    private static void writeRandomClass(Path dir, int i, List<String> deps, int offset) throws IOException {
        StringBuilder body = new StringBuilder(i + "L + " + offset + "L");
        for (String dep : deps) {
            int j = Integer.parseInt(dep.substring(1));
            body.append(" + p").append(j).append(".C").append(j).append(".f()");
        }
        write(dir.resolve("t" + i + "/src/p" + i + "/C" + i + ".java"),
                "package p" + i + "; public class C" + i + " { public static long f() { return " + body + "; } }");
    }

    private static long expectedValue(int i, Map<String, List<String>> edges, Map<Integer, Integer> offsets) {
        long value = i + offsets.getOrDefault(i, 0);
        for (String dep : edges.get("t" + i)) {
            value += expectedValue(Integer.parseInt(dep.substring(1)), edges, offsets);
        }
        return value;
    }

    @Test
    @EnabledIf("com.forgegraph.compile.Javac#isAvailable")
    void aRandomRealProjectBuildsAndRebuildsIdenticallyAtAnyConcurrencyAndTheClassesLinkUp() throws Exception {
        int size = 7;
        Path sequential = Files.createDirectories(base.resolve("rsequential"));
        Path parallel = Files.createDirectories(base.resolve("rparallel"));
        Map<Integer, Integer> offsets = new TreeMap<>();
        Map<String, List<String>> edges = writeRandomRealProject(sequential, new Random(20260920), size, offsets);
        writeRandomRealProject(parallel, new Random(20260920), size, offsets);
        DependencyGraph graph = new DependencyGraph(edges);

        RunResult first1 = new BuildEngine(sequential, new JavacCompiler(), 1).run();
        RunResult first8 = new BuildEngine(parallel, new JavacCompiler(), 8).run();
        assertTrue(first1.succeeded() && first8.succeeded());
        assertEquals(first1.reports(), first8.reports());
        List<String> all = graph.targets();
        assertEquals(expectedValue(size - 1, edges, offsets), invokeStatic(parallel, all, "p" + (size - 1) + ".C" + (size - 1), "f"));

        // change one target that has dependents, if there is one, and see exactly the right things rebuild
        int edited = 0;
        for (int i = 0; i < size; i++) {
            if (!graph.transitiveDependentsOf("t" + i).isEmpty()) {
                edited = i;
                break;
            }
        }
        offsets.put(edited, 1000);
        writeRandomClass(sequential, edited, edges.get("t" + edited), 1000);
        writeRandomClass(parallel, edited, edges.get("t" + edited), 1000);
        Set<String> expectedRebuilt = new TreeSet<>(graph.transitiveDependentsOf("t" + edited));
        expectedRebuilt.add("t" + edited);

        RunResult second1 = new BuildEngine(sequential, new JavacCompiler(), 1).run();
        RunResult second8 = new BuildEngine(parallel, new JavacCompiler(), 8).run();

        assertEquals(second1.reports(), second8.reports());
        Set<String> rebuilt = new TreeSet<>();
        second8.reports().stream().filter(r -> r.state() == TaskState.SUCCESS).map(TargetReport::target).forEach(rebuilt::add);
        assertEquals(expectedRebuilt, rebuilt, "exactly the edited target and everything that depends on it");
        for (String target : all) {
            assertEquals(snapshot(sequential.resolve(".forgegraph/artifacts").resolve(target)),
                    snapshot(parallel.resolve(".forgegraph/artifacts").resolve(target)), target);
        }
        assertEquals(expectedValue(size - 1, edges, offsets), invokeStatic(parallel, all, "p" + (size - 1) + ".C" + (size - 1), "f"),
                "the rebuilt classes were compiled against the rebuilt dependencies");
    }

    // =====================================================================================================
    // Repetition under contention, with a fake compiler so that thousands of builds are cheap
    // =====================================================================================================

    private static Map<String, List<String>> randomEdges(Random random, int size) {
        Map<String, List<String>> edges = new TreeMap<>();
        for (int i = 0; i < size; i++) {
            List<String> deps = new ArrayList<>();
            for (int j = 0; j < i; j++) {
                if (random.nextInt(100) < 25) {
                    deps.add(String.format("t%02d", j));
                }
            }
            edges.put(String.format("t%02d", i), deps);
        }
        return edges;
    }

    private static TestProject project(Path dir, Map<String, List<String>> edges) {
        String[] spec = new String[edges.size() * 2];
        int i = 0;
        for (Map.Entry<String, List<String>> entry : edges.entrySet()) {
            spec[i++] = entry.getKey();
            spec[i++] = String.join(",", entry.getValue());
        }
        return new TestProject(dir).targets(spec);
    }

    @Test
    void manyRepeatedWideBuildsNeverLoseOrDuplicateWorkAtAnyConcurrency() throws IOException {
        for (int iteration = 0; iteration < 200; iteration++) {
            Random random = new Random(iteration);
            Map<String, List<String>> edges = randomEdges(random, 24);
            Path dir = Files.createDirectories(base.resolve("repeat" + iteration));
            project(dir, edges);
            DependencyGraph graph = new DependencyGraph(edges);
            Set<String> failing = new TreeSet<>();
            if (iteration % 3 == 0) {
                for (String target : graph.targets()) {
                    if (random.nextInt(100) < 10) {
                        failing.add(target);
                    }
                }
            }
            Map<String, AtomicInteger> compiles = new ConcurrentHashMap<>();
            FakeCompiler compiler = FakeCompiler.of(request -> {
                String target = FakeCompiler.targetOf(request);
                compiles.computeIfAbsent(target, k -> new AtomicInteger()).incrementAndGet();
                try {
                    if (failing.contains(target)) {
                        return new CompileResult(1, "error", List.of("fake"));
                    }
                    Files.writeString(request.outputDir().resolve("S.class"), "ok");
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
                return new CompileResult(0, "", List.of("fake"));
            });

            RunResult result = new BuildEngine(dir, compiler, 1 + iteration % 8).run();

            // Expected outcome of every target, in dependency order: a target whose dependency did not succeed never
            // runs (it is blocked even if it was itself "set to fail"), otherwise it succeeds or fails as configured.
            Map<String, TaskState> expected = new TreeMap<>();
            for (String target : graph.targets()) { // index order is dependency order: edges only point backwards
                boolean blockedByDependency = edges.get(target).stream().anyMatch(d -> expected.get(d) != TaskState.SUCCESS);
                expected.put(target, blockedByDependency ? TaskState.BLOCKED
                        : failing.contains(target) ? TaskState.FAILED : TaskState.SUCCESS);
            }
            String where = "iteration " + iteration;
            assertEquals(expected, states(result), where);
            Set<String> ran = new TreeSet<>();
            expected.forEach((t, st) -> {
                if (st != TaskState.BLOCKED) {
                    ran.add(t);
                }
            });
            assertEquals(ran, new TreeSet<>(compiles.keySet()), where + ": compiled exactly the targets that could run");
            compiles.forEach((t, n) -> assertEquals(1, n.get(), where + ": " + t));
            long successes = expected.values().stream().filter(st -> st == TaskState.SUCCESS).count();
            assertEquals(successes, new StateStore(dir.resolve(".forgegraph")).load().records().size(),
                    "iteration " + iteration + ": one record per success, none lost to a racing save");
        }
    }

    @Test
    void sequentialAndParallelRunsOfRandomGraphsWithFailuresLeaveIdenticalDisks() throws IOException {
        for (int seed = 0; seed < 60; seed++) {
            Random random = new Random(1000 + seed);
            Map<String, List<String>> edges = randomEdges(random, 12);
            Path one = Files.createDirectories(base.resolve("eq1-" + seed));
            Path eight = Files.createDirectories(base.resolve("eq8-" + seed));
            project(one, edges);
            project(eight, edges);
            List<String> failing = new ArrayList<>();
            for (String target : edges.keySet()) {
                if (random.nextInt(100) < 15) {
                    failing.add(target);
                }
            }
            String[] failingArray = failing.toArray(new String[0]);

            RunResult sequential = new BuildEngine(one, FakeCompiler.failingFor(failingArray), 1).run();
            RunResult parallel = new BuildEngine(eight, FakeCompiler.failingFor(failingArray), 8).run();

            assertEquals(sequential.reports(), parallel.reports(), "seed " + seed);
            assertEquals(snapshot(one.resolve(".forgegraph")), snapshot(eight.resolve(".forgegraph")),
                    "seed " + seed + ": artifacts and state.json must be byte-identical");
        }
    }

    // =====================================================================================================
    // The state file while many workers are saving to it
    // =====================================================================================================

    @Test
    void theStateFileIsAlwaysCompleteAndNeverLosesARecordWhileWorkersFinishConcurrently() throws Exception {
        for (int round = 0; round < 6; round++) {
            Path dir = Files.createDirectories(base.resolve("monitor" + round));
            Map<String, List<String>> edges = new TreeMap<>();
            for (int i = 0; i < 24; i++) {
                edges.put(String.format("t%02d", i), List.of());
            }
            project(dir, edges);
            Path stateFile = dir.resolve(".forgegraph/state.json");
            AtomicBoolean finished = new AtomicBoolean();
            List<String> violations = Collections.synchronizedList(new ArrayList<>());
            int[] highWater = {0};
            CountDownLatch monitoring = new CountDownLatch(1);
            Thread monitor = new Thread(() -> {
                monitoring.countDown();
                while (!finished.get()) {
                    try {
                        if (!Files.exists(stateFile)) {
                            continue;
                        }
                        String text = Files.readString(stateFile);
                        JsonElement parsed = JsonParser.parseString(text); // throws if the file is ever partial
                        int records = parsed.getAsJsonObject().getAsJsonArray("targets").size();
                        if (records < highWater[0]) {
                            violations.add("records went from " + highWater[0] + " down to " + records);
                        }
                        highWater[0] = Math.max(highWater[0], records);
                    } catch (NoSuchFileException e) {
                        // the file was between two versions: not an error, the rename itself is atomic
                    } catch (Exception e) {
                        violations.add("unreadable state file: " + e);
                    }
                }
            });
            monitor.start();
            monitoring.await();

            RunResult result = new BuildEngine(dir, FakeCompiler.succeeding(), 8).run();
            finished.set(true);
            monitor.join();

            assertTrue(result.succeeded());
            assertEquals(List.of(), violations, "round " + round);
            assertEquals(24, new StateStore(dir.resolve(".forgegraph")).load().records().size(), "round " + round);
        }
    }
}
