package com.forgegraph.bench;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Compares ForgeGraph with plain {@code javac}, Maven and Gradle on the same generated project of 100 modules.
 * Every tool gets its own copy of the sources. Each edit is made in every copy, and then the tools are timed one
 * after another, so all of them build the same change at about the same moment.
 *
 * <p>Two parts: five scenarios with 2 warm-up runs and 7 measured runs each, and the 50 builds of
 * {@link DaySchedule} on 3 fresh projects.
 *
 * <p>Checks: ForgeGraph must rebuild exactly the expected modules. Maven and Gradle must exit with 0 and must have
 * written new class files in every edited module. How many modules they recompile is recorded, not prescribed,
 * because the tools differ on purpose: Gradle skips the modules above a change when only a method body changed.
 *
 * <p>Usage: {@code java -cp target/test-classes:target/classes com.forgegraph.bench.ToolsBenchmark <outDir>}.
 * Needs {@code mvn} and {@code gradle} on the PATH.
 */
public final class ToolsBenchmark {

    private static final int DAYS = 3;

    /** One timed build: how long it took, how many modules were recompiled, and whether it passed its checks. */
    record Run(long millis, int recompiled, boolean correct) {
    }

    /** One scenario: whether to delete the tool's output first, and which modules to edit before each run. */
    private record Scenario(String name, boolean clean, List<String> edited) {
    }

    /** One way of building the project, with its own copy of the sources. */
    private abstract static class Tool {
        final String id;
        final String label;
        final ProjectGenerator.Project project;

        Tool(String id, String label, ProjectGenerator.Project project) {
            this.id = id;
            this.label = label;
            this.project = project;
        }

        abstract Run build(Set<String> edited, Set<String> expected) throws IOException, InterruptedException;

        /** Deletes what the tool built, so its next build starts from nothing. */
        abstract void clean() throws IOException;
    }

    /** One javac call over every source file. It always compiles everything, so there is nothing to clean. */
    private static final class Javac extends Tool {
        private final Path work;

        Javac(ProjectGenerator.Project project, Path work) {
            super("javac", "plain javac", project);
            this.work = work;
        }

        @Override
        Run build(Set<String> edited, Set<String> expected) throws IOException, InterruptedException {
            return new Run(Benchmark.javacAll(project, work).millis(), project.dependencies().size(), true);
        }

        @Override
        void clean() {
        }
    }

    private static final class ForgeGraph extends Tool {

        ForgeGraph(ProjectGenerator.Project project) {
            super("forgegraph", "ForgeGraph", project);
        }

        @Override
        Run build(Set<String> edited, Set<String> expected) throws IOException, InterruptedException {
            Benchmark.Timed timed = Benchmark.runForgeGraph(project.root());
            Set<String> rebuilt = BenchSupport.rebuiltTargets(timed.output());
            boolean correct = timed.exitCode() == 0 && rebuilt.equals(expected);
            if (!correct) {
                System.out.println("WRONG, ForgeGraph: exit " + timed.exitCode() + ", rebuilt " + rebuilt
                        + ", expected " + expected);
                timed.output().forEach(line -> System.out.println("    " + line));
            }
            return new Run(timed.millis(), rebuilt.size(), correct);
        }

        @Override
        void clean() throws IOException {
            Benchmark.deleteTree(project.root().resolve(".forgegraph"));
        }
    }

    /** Maven or Gradle: a command run in the project folder. Each module has its own output folder. */
    private static final class External extends Tool {
        private final List<String> command;
        private final String outputDir;
        private final String classesDir;

        External(String id, String label, ProjectGenerator.Project project, List<String> command, String outputDir,
                String classesDir) {
            super(id, label, project);
            this.command = command;
            this.outputDir = outputDir;
            this.classesDir = classesDir;
        }

        @Override
        Run build(Set<String> edited, Set<String> expected) throws IOException, InterruptedException {
            Map<String, Long> before = classStamps();
            Benchmark.Timed timed = Benchmark.time(project.root(), command.toArray(String[]::new));
            Set<String> recompiled = recompiled(before, classStamps());
            boolean correct = timed.exitCode() == 0 && recompiled.containsAll(edited);
            if (!correct) {
                System.out.println("WRONG, " + label + ": exit " + timed.exitCode() + ", recompiled " + recompiled
                        + ", edited " + edited);
                timed.output().forEach(line -> System.out.println("    " + line));
            }
            return new Run(timed.millis(), recompiled.size(), correct);
        }

        @Override
        void clean() throws IOException {
            for (String module : project.dependencies().keySet()) {
                Benchmark.deleteTree(project.root().resolve(module).resolve(outputDir));
            }
        }

        /** For every module, the newest modification time among its class files, or -1 if it has none. */
        private Map<String, Long> classStamps() throws IOException {
            Map<String, Long> stamps = new LinkedHashMap<>();
            for (String module : project.dependencies().keySet()) {
                Path classes = project.root().resolve(module).resolve(classesDir);
                long newest = -1;
                if (Files.isDirectory(classes)) {
                    try (Stream<Path> files = Files.walk(classes)) {
                        for (Path file : files.filter(f -> f.toString().endsWith(".class")).toList()) {
                            newest = Math.max(newest, Files.getLastModifiedTime(file).toMillis());
                        }
                    }
                }
                stamps.put(module, newest);
            }
            return stamps;
        }
    }

    private final Path gradleHome;
    private final List<String> scenarioRaw = new ArrayList<>(
            List.of("scenario,tool,run,millis,modules_recompiled,correct"));
    private final List<String> scenarioRows = new ArrayList<>(
            List.of("scenario,tool,median_ms,min_ms,max_ms,modules_recompiled,correct"));
    private final List<String> dayRaw = new ArrayList<>();
    private final List<String> summary = new ArrayList<>();
    private boolean allCorrect = true;

    private ToolsBenchmark(Path gradleHome) {
        this.gradleHome = gradleHome;
    }

    public static void main(String[] args) throws Exception {
        if (args.length != 1) {
            System.err.println("Usage: ToolsBenchmark <outDir>");
            System.exit(2);
        }
        Benchmark.requireJar();
        Path outDir = Path.of(args[0]);

        // Gradle keeps its daemon and caches here, so the run neither uses nor changes ~/.gradle.
        Path gradleHome = Files.createTempDirectory("forgegraph-gradle-home-");
        ToolsBenchmark benchmark = new ToolsBenchmark(gradleHome);
        try {
            printVersion("mvn", "-v");
            printVersion("gradle", "-g", gradleHome.toString(), "--version");
            benchmark.runScenarios();
            benchmark.runDays();
        } finally {
            stopGradle(gradleHome);
        }

        Files.createDirectories(outDir);
        Files.write(outDir.resolve("scenarios.csv"), benchmark.scenarioRows);
        Files.write(outDir.resolve("scenarios-raw.csv"), benchmark.scenarioRaw);
        Files.write(outDir.resolve("day-raw.csv"), benchmark.dayRaw);
        Files.write(outDir.resolve("summary.txt"), benchmark.summary);

        System.out.println();
        benchmark.scenarioRows.forEach(System.out::println);
        System.out.println();
        benchmark.summary.forEach(System.out::println);
        System.out.println("Wrote scenarios.csv, scenarios-raw.csv, day-raw.csv and summary.txt in " + outDir);

        if (!benchmark.allCorrect) {
            System.out.println("At least one build was WRONG.");
            System.exit(1);
        }
    }

    /** Stops the Gradle daemon and deletes its folder. The daemon still writes while it shuts down, so retry. */
    private static void stopGradle(Path gradleHome) throws IOException, InterruptedException {
        Benchmark.time(Path.of("."), "gradle", "-g", gradleHome.toString(), "--stop");
        for (int attempt = 1; attempt <= 5; attempt++) {
            try {
                Benchmark.deleteTree(gradleHome);
                return;
            } catch (IOException e) {
                Thread.sleep(1000);
            }
        }
        System.out.println("Could not delete " + gradleHome + "; it is safe to delete by hand.");
    }

    /** The modules whose class files are newer (or new) after a build. */
    static Set<String> recompiled(Map<String, Long> before, Map<String, Long> after) {
        Set<String> changed = new TreeSet<>();
        for (Map.Entry<String, Long> entry : after.entrySet()) {
            if (!entry.getValue().equals(before.get(entry.getKey()))) {
                changed.add(entry.getKey());
            }
        }
        return changed;
    }

    /** One line for one tool: the median of its day totals, then every day's total. */
    static String totalLine(String label, List<Long> dayTotalsMs) {
        String days = dayTotalsMs.stream()
                .map(ms -> String.format(Locale.ROOT, "%.1f", ms / 1000.0))
                .collect(Collectors.joining(", "));
        return String.format(Locale.ROOT, "%s: %.1f s (days: %s)", label,
                Benchmark.Stats.of(dayTotalsMs).median() / 1000.0, days);
    }

    private static void printVersion(String... command) throws InterruptedException {
        try {
            Benchmark.Timed timed = Benchmark.time(Path.of("."), command);
            if (timed.exitCode() != 0) {
                throw new IOException("exit code " + timed.exitCode());
            }
            System.out.println("== " + String.join(" ", command));
            timed.output().stream().filter(line -> !line.isBlank()).forEach(line -> System.out.println("    " + line));
        } catch (IOException e) {
            System.err.println("Cannot run '" + command[0] + "' (" + e.getMessage() + "); it must be on the PATH");
            System.exit(2);
        }
    }

    /** Generates one copy of the project per tool and builds each once, not timed, so every copy is up to date. */
    private List<Tool> tools(Path work) throws IOException, InterruptedException {
        List<Tool> tools = new ArrayList<>();
        tools.add(new Javac(generate(work, "javac"), work));
        tools.add(new ForgeGraph(generate(work, "forgegraph")));
        tools.add(maven(work, "maven", "Maven", List.of()));
        tools.add(maven(work, "maven_parallel", "Maven, parallel (-T 1C)", List.of("-T", "1C")));
        tools.add(gradle(work, "gradle", "Gradle", List.of()));
        tools.add(gradle(work, "gradle_tuned", "Gradle, parallel + configuration cache",
                List.of("--parallel", "--configuration-cache")));

        Set<String> all = tools.get(0).project.dependencies().keySet();
        for (Tool tool : tools) {
            if (!tool.build(Set.of(), all).correct()) {
                throw new IllegalStateException("The first build with " + tool.label + " failed");
            }
        }
        return tools;
    }

    private static ProjectGenerator.Project generate(Path work, String folder) throws IOException {
        return ProjectGenerator.generate(work.resolve(folder), Benchmark.MODULES);
    }

    /** Offline and quiet. The compile phase stops after compiling: no tests and no jars. */
    private static Tool maven(Path work, String id, String label, List<String> extra) throws IOException {
        ProjectGenerator.Project project = generate(work, id);
        BuildFiles.writeMaven(project);
        List<String> command = new ArrayList<>(List.of("mvn", "-o", "-q"));
        command.addAll(extra);
        command.add("compile");
        return new External(id, label, project, command, "target", "target/classes");
    }

    /** Offline and quiet, with the daemon (Gradle's default). The classes task stops after compiling. */
    private Tool gradle(Path work, String id, String label, List<String> extra) throws IOException {
        ProjectGenerator.Project project = generate(work, id);
        BuildFiles.writeGradle(project);
        List<String> command = new ArrayList<>(List.of("gradle", "-g", gradleHome.toString(), "--offline", "-q"));
        command.addAll(extra);
        command.add("classes");
        return new External(id, label, project, command, "build", "build/classes/java/main");
    }

    private void runScenarios() throws IOException, InterruptedException {
        Path work = Files.createTempDirectory("forgegraph-tools-");
        System.out.println("== scenarios, " + Benchmark.MODULES + " modules, in " + work);
        List<Tool> tools = tools(work);
        ProjectGenerator.Project shape = tools.get(0).project;
        List<Scenario> scenarios = List.of(
                new Scenario("clean build", true, List.of()),
                new Scenario("nothing changed", false, List.of()),
                new Scenario("1 top-layer module edited", false, List.of(shape.leaf())),
                new Scenario("1 middle-layer module edited", false,
                        List.of(shape.layer(ProjectGenerator.LAYERS / 2).get(0))),
                new Scenario("1 bottom-layer module edited", false, List.of(shape.core())));

        int editNumber = 1;
        for (Scenario scenario : scenarios) {
            Set<String> edited = Set.copyOf(scenario.edited());
            Set<String> expected = scenario.clean() ? shape.dependencies().keySet() : shape.expectedRebuild(edited);
            Map<Tool, List<Long>> times = new LinkedHashMap<>();
            Map<Tool, Run> last = new LinkedHashMap<>();
            Set<Tool> wrong = new HashSet<>();
            for (int run = 1; run <= Benchmark.WARMUP_RUNS + Benchmark.MEASURED_RUNS; run++) {
                boolean warmup = run <= Benchmark.WARMUP_RUNS;
                for (Tool tool : tools) {
                    if (scenario.clean()) {
                        tool.clean();
                    }
                    for (String module : scenario.edited()) {
                        ProjectGenerator.editCode(tool.project, module, editNumber);
                    }
                    Run result = tool.build(edited, expected);
                    if (!warmup) {
                        times.computeIfAbsent(tool, t -> new ArrayList<>()).add(result.millis());
                    }
                    if (!result.correct()) {
                        wrong.add(tool);
                    }
                    last.put(tool, result);
                    scenarioRaw.add(scenario.name() + "," + tool.id + ","
                            + (warmup ? "warmup" : run - Benchmark.WARMUP_RUNS) + "," + result.millis() + ","
                            + result.recompiled() + "," + (result.correct() ? "yes" : "WRONG"));
                }
                editNumber++;
            }
            for (Tool tool : tools) {
                Benchmark.Stats stats = Benchmark.Stats.of(times.get(tool));
                boolean correct = !wrong.contains(tool);
                allCorrect &= correct;
                scenarioRows.add(scenario.name() + "," + tool.id + "," + stats.median() + "," + stats.min() + ","
                        + stats.max() + "," + last.get(tool).recompiled() + "," + (correct ? "yes" : "WRONG"));
                System.out.println(scenario.name() + ", " + tool.label + ": " + stats + ", "
                        + last.get(tool).recompiled() + " modules recompiled" + (correct ? "" : "  WRONG"));
            }
        }
        Benchmark.deleteTree(work);
    }

    private void runDays() throws IOException, InterruptedException {
        Map<String, List<Long>> totals = new LinkedHashMap<>();
        int builds = 0;
        for (int day = 1; day <= DAYS; day++) {
            Path work = Files.createTempDirectory("forgegraph-tools-day-");
            System.out.println("== day " + day + " of " + DAYS + ", " + Benchmark.MODULES + " modules, in " + work);
            List<Tool> tools = tools(work);
            ProjectGenerator.Project shape = tools.get(0).project;
            // The same seed gives the same 50 builds every day, and the same 50 as DayBenchmark.
            List<DaySchedule.Step> schedule = DaySchedule.build(shape, Benchmark.SEED);
            builds = schedule.size();
            if (dayRaw.isEmpty()) {
                dayRaw.add("day,step,kind_of_edit,modules_changed,"
                        + tools.stream().map(tool -> tool.id + "_ms," + tool.id + "_recompiled")
                                .collect(Collectors.joining(","))
                        + ",correct");
            }

            Map<Tool, Long> dayTotal = new LinkedHashMap<>();
            for (DaySchedule.Step step : schedule) {
                Set<String> edited = Set.copyOf(step.modules());
                Set<String> expected = shape.expectedRebuild(step.modules());
                StringBuilder row = new StringBuilder(day + "," + step.number() + "," + step.kind() + ","
                        + step.modules().size());
                StringBuilder line = new StringBuilder("step " + step.number() + " (" + step.kind() + ", "
                        + step.modules().size() + " edited):");
                boolean correct = true;
                for (Tool tool : tools) {
                    // The step number is the new value written into each edited line, so every edit is real.
                    for (String module : step.modules()) {
                        ProjectGenerator.editCode(tool.project, module, step.number());
                    }
                    Run result = tool.build(edited, expected);
                    correct &= result.correct();
                    dayTotal.merge(tool, result.millis(), Long::sum);
                    row.append(",").append(result.millis()).append(",").append(result.recompiled());
                    line.append(" ").append(tool.id).append(" ").append(result.millis()).append(" ms/")
                            .append(result.recompiled()).append(";");
                }
                allCorrect &= correct;
                dayRaw.add(row + "," + (correct ? "yes" : "WRONG"));
                System.out.println(line + (correct ? "" : "  WRONG"));
            }
            for (Tool tool : tools) {
                totals.computeIfAbsent(tool.label, label -> new ArrayList<>()).add(dayTotal.get(tool));
            }
            Benchmark.deleteTree(work);
        }

        summary.add(builds + " builds, median total of " + DAYS + " days:");
        totals.forEach((label, dayTotals) -> summary.add(totalLine(label, dayTotals)));
        summary.add("Seed: " + Benchmark.SEED);
    }
}
