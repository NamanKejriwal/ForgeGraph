package com.forgegraph.bench;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;

/**
 * Times ForgeGraph from the outside: every run is a fresh {@code java -jar target/forgegraph.jar run} process, timed
 * with {@link System#nanoTime()} from start to exit. Edits and cleanup happen before the timer starts.
 *
 * <p>After every run it checks the exit code and that the REBUILT targets are exactly the ones the generator says
 * should rebuild. After every scenario it checks the artifacts byte for byte against a clean build of a copy.
 *
 * <p>Usage: {@code java -cp target/test-classes:target/classes com.forgegraph.bench.Benchmark <outDir> <sizes...>}
 */
public final class Benchmark {

    static final int WARMUP_RUNS = 2;
    static final int MEASURED_RUNS = 7;

    /** Settings shared by the sweep and the day of coding. The seed makes the random picks repeatable. */
    static final int MODULES = 100;
    static final long SEED = 42;

    private static final String JAVA_BIN = Path.of(System.getProperty("java.home"), "bin").toString();
    private static final Path JAR = Path.of("target", "forgegraph.jar").toAbsolutePath();

    /** What to change before each run. {@code editNumber} is new every run, so every edit is a real change. */
    interface Setup {
        void before(int editNumber) throws IOException;
    }

    /** One scenario: what to change before each run, and which targets must rebuild. */
    record Scenario(String name, Setup setup, Set<String> expected) {
    }

    record Row(String scenario, int size, Stats forgegraph, Stats baseline, int rebuilt, boolean correct) {
    }

    record Stats(long median, long min, long max) {
        static Stats of(List<Long> millis) {
            List<Long> sorted = millis.stream().sorted().toList();
            return new Stats(sorted.get(sorted.size() / 2), sorted.get(0), sorted.get(sorted.size() - 1));
        }
    }

    record Timed(long millis, int exitCode, List<String> output) {
    }

    private final List<String> csv = new ArrayList<>(List.of("size,scenario,run,millis,rebuilt,correct"));
    private int editNumber = 1;

    public static void main(String[] args) throws Exception {
        if (args.length < 2) {
            System.err.println("Usage: Benchmark <outDir> <size> [size...]");
            System.exit(2);
        }
        requireJar();
        Path outDir = Path.of(args[0]);
        List<Row> rows = new ArrayList<>();
        Benchmark benchmark = new Benchmark();
        for (int i = 1; i < args.length; i++) {
            rows.addAll(benchmark.runSize(Integer.parseInt(args[i])));
        }

        String table = table(rows);
        System.out.println();
        System.out.println(table);
        Files.createDirectories(outDir);
        Files.writeString(outDir.resolve("results.md"), table);
        Files.write(outDir.resolve("raw.csv"), benchmark.csv);
        System.out.println("Wrote " + outDir.resolve("results.md") + " and " + outDir.resolve("raw.csv"));

        if (rows.stream().anyMatch(row -> !row.correct())) {
            System.out.println("At least one scenario was WRONG.");
            System.exit(1);
        }
    }

    /** Stops the program if the jar to time has not been built. */
    static void requireJar() {
        if (!Files.isRegularFile(JAR)) {
            System.err.println("Missing " + JAR + "; run 'mvn package' first");
            System.exit(2);
        }
    }

    private List<Row> runSize(int size) throws IOException, InterruptedException {
        Path work = Files.createTempDirectory("forgegraph-bench-");
        ProjectGenerator.Project project = ProjectGenerator.generate(work.resolve("project"), size);
        System.out.println("== " + size + " targets, " + project.sourceFiles().size() + " source files, in " + work);

        Stats baseline = baseline(project, work);
        System.out.println("baseline javac: " + baseline);

        Set<String> all = project.dependencies().keySet();
        Set<String> downstreamOfCore = project.expectedRebuild(project.core());
        List<Scenario> scenarios = List.of(
                new Scenario("clean build", n -> deleteTree(project.root().resolve(".forgegraph")), all),
                new Scenario("no change", n -> { }, Set.of()),
                new Scenario("code edit, top-layer target",
                        n -> ProjectGenerator.editCode(project, project.leaf(), n), Set.of(project.leaf())),
                new Scenario("code edit, t000",
                        n -> ProjectGenerator.editCode(project, project.core(), n), downstreamOfCore),
                new Scenario("comment edit, t000",
                        n -> ProjectGenerator.editComment(project, project.core(), n), downstreamOfCore));

        List<Row> rows = new ArrayList<>();
        for (Scenario scenario : scenarios) {
            rows.add(runScenario(project, work, scenario, baseline));
        }
        deleteTree(work);
        return rows;
    }

    Row runScenario(ProjectGenerator.Project project, Path work, Scenario scenario, Stats baseline)
            throws IOException, InterruptedException {
        boolean correct = true;
        List<Long> times = new ArrayList<>();
        int lastRebuilt = 0;
        for (int run = 1; run <= WARMUP_RUNS + MEASURED_RUNS; run++) {
            scenario.setup().before(editNumber++);
            Timed timed = runForgeGraph(project.root());
            Set<String> rebuilt = BenchSupport.rebuiltTargets(timed.output());
            lastRebuilt = rebuilt.size();
            boolean ok = timed.exitCode() == 0 && rebuilt.equals(scenario.expected());
            if (!ok) {
                correct = false;
                System.out.println("WRONG in run " + run + ": exit " + timed.exitCode() + ", rebuilt " + rebuilt
                        + ", expected " + scenario.expected());
                timed.output().forEach(line -> System.out.println("    " + line));
            }
            record(times, project.dependencies().size(), scenario.name(), run, timed.millis(), rebuilt.size() + "," + ok);
        }

        if (!matchesCleanBuild(project, work)) {
            correct = false;
            System.out.println("WRONG: artifacts after '" + scenario.name() + "' differ from a clean build");
        }
        Stats stats = Stats.of(times);
        System.out.println(scenario.name() + ": " + stats + (correct ? "" : "  WRONG"));
        return new Row(scenario.name(), project.dependencies().size(), stats, baseline,
                lastRebuilt, correct);
    }

    /** One javac call over every source file: what you would do without a build tool. */
    Stats baseline(ProjectGenerator.Project project, Path work) throws IOException, InterruptedException {
        List<Long> times = new ArrayList<>();
        for (int run = 1; run <= WARMUP_RUNS + MEASURED_RUNS; run++) {
            Timed timed = javacAll(project, work);
            record(times, project.dependencies().size(), "baseline javac", run, timed.millis(), ",");
        }
        return Stats.of(times);
    }

    /** One plain javac call over every source file of the project, into a fresh output folder under {@code work}. */
    static Timed javacAll(ProjectGenerator.Project project, Path work) throws IOException, InterruptedException {
        Path argFile = work.resolve("all-sources.txt");
        Files.write(argFile, project.sourceFiles().stream().map(Path::toString).toList());
        Path out = work.resolve("baseline-out");
        deleteTree(out);
        Timed timed = time(work, JAVA_BIN + "/javac", "-d", out.toString(), "@" + argFile);
        if (timed.exitCode() != 0) {
            throw new IllegalStateException("Baseline javac failed:\n" + String.join("\n", timed.output()));
        }
        return timed;
    }

    /** Keeps the time of a measured run (warm-up runs are only logged) and adds a row to the CSV. */
    private void record(List<Long> times, int size, String name, int run, long millis, String rest) {
        boolean warmup = run <= WARMUP_RUNS;
        if (!warmup) {
            times.add(millis);
        }
        csv.add(size + "," + name + "," + (warmup ? "warmup" : run - WARMUP_RUNS) + "," + millis + "," + rest);
    }

    /** Builds a fresh copy of the sources from scratch and compares its artifacts with the project's. */
    static boolean matchesCleanBuild(ProjectGenerator.Project project, Path work)
            throws IOException, InterruptedException {
        Path copy = work.resolve("clean-copy");
        deleteTree(copy);
        BenchSupport.copySources(project.root(), copy);
        Timed timed = runForgeGraph(copy);
        boolean same = timed.exitCode() == 0
                && BenchSupport.sameTree(project.root().resolve(".forgegraph/artifacts"),
                        copy.resolve(".forgegraph/artifacts"));
        deleteTree(copy);
        return same;
    }

    /** Builds the project once, not timed, so that a run starts from an up-to-date project. */
    static void initialBuild(Path projectRoot) throws IOException, InterruptedException {
        Timed first = runForgeGraph(projectRoot);
        if (first.exitCode() != 0) {
            throw new IllegalStateException("The first build failed:\n" + String.join("\n", first.output()));
        }
    }

    static Timed runForgeGraph(Path projectRoot) throws IOException, InterruptedException {
        return time(projectRoot, JAVA_BIN + "/java", "-jar", JAR.toString(), "run");
    }

    /** Runs a command in a folder and times it from start to exit; standard error is merged into the output. */
    static Timed time(Path directory, String... command) throws IOException, InterruptedException {
        long start = System.nanoTime();
        Process process = new ProcessBuilder(command).directory(directory.toFile()).redirectErrorStream(true).start();
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        int exitCode = process.waitFor();
        long millis = (System.nanoTime() - start) / 1_000_000;
        return new Timed(millis, exitCode, output.lines().toList());
    }

    private static String table(List<Row> rows) {
        StringBuilder md = new StringBuilder();
        md.append("| Scenario | Targets | ForgeGraph median (min–max) ms | Plain javac median ms | Targets rebuilt | Rebuilt % | Correct |\n");
        md.append("|---|---:|---:|---:|---:|---:|---|\n");
        for (Row row : rows) {
            md.append(String.format("| %s | %d | %d (%d–%d) | %d | %d | %.0f%% | %s |%n",
                    row.scenario(), row.size(), row.forgegraph().median(), row.forgegraph().min(),
                    row.forgegraph().max(), row.baseline().median(), row.rebuilt(),
                    100.0 * row.rebuilt() / row.size(), row.correct() ? "yes" : "WRONG"));
        }
        return md.toString();
    }

    static void deleteTree(Path path) throws IOException {
        if (!Files.exists(path)) {
            return;
        }
        try (Stream<Path> paths = Files.walk(path)) {
            for (Path p : paths.sorted(Comparator.reverseOrder()).toList()) {
                Files.delete(p);
            }
        }
    }
}
