package com.forgegraph.bench;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Random;

/**
 * The "% changed" sweep. One project of {@link Benchmark#MODULES} modules; for 0, 1, 5, 10, 25, 50 and 100 percent of
 * the modules changed, it times a ForgeGraph rebuild and a plain {@code javac} of everything, in two cases:
 *
 * <ul>
 *   <li>best: the modules with the fewest dependents are changed first (top layer, then down);</li>
 *   <li>realistic: modules picked at random with a fixed seed ({@link Benchmark#SEED}).</li>
 * </ul>
 *
 * <p>Each level is a {@link Benchmark.Scenario}, so it gets the same runs and checks as every other benchmark:
 * 2 warm-up and 7 measured runs from an up-to-date project, a real one-line code edit in each chosen module before
 * every run, exit code and exact REBUILT set after every run, and artifacts compared with a clean build.
 *
 * <p>Usage: {@code java -cp target/test-classes:target/classes com.forgegraph.bench.SweepBenchmark <outDir>}
 */
public final class SweepBenchmark {

    private static final String BEST = "best";
    private static final String REALISTIC = "realistic";
    private static final int[] PERCENTS = {0, 1, 5, 10, 25, 50, 100};
    private static final String CSV_HEADER = "case,percent_changed,modules_changed,modules_rebuilt,"
            + "forgegraph_median_ms,forgegraph_min_ms,forgegraph_max_ms,javac_median_ms,correct";

    /** What the break-even rule needs from one row: the level and the two median times. */
    record Level(int percent, long forgegraphMs, long javacMs) {
    }

    private record Result(String kind, int percent, int changed, Benchmark.Row row) {
    }

    public static void main(String[] args) throws Exception {
        if (args.length != 1) {
            System.err.println("Usage: SweepBenchmark <outDir>");
            System.exit(2);
        }
        Benchmark.requireJar();
        Path outDir = Path.of(args[0]);

        List<Result> results = run();

        List<String> csv = new ArrayList<>(List.of(CSV_HEADER));
        for (Result result : results) {
            Benchmark.Row row = result.row();
            csv.add(result.kind() + "," + result.percent() + "," + result.changed() + "," + row.rebuilt() + ","
                    + row.forgegraph().median() + "," + row.forgegraph().min() + "," + row.forgegraph().max() + ","
                    + row.baseline().median() + "," + (row.correct() ? "yes" : "WRONG"));
        }
        Files.createDirectories(outDir);
        Files.write(outDir.resolve("sweep.csv"), csv);

        System.out.println();
        csv.forEach(System.out::println);
        for (String kind : List.of(BEST, REALISTIC)) {
            List<Level> levels = results.stream().filter(result -> result.kind().equals(kind))
                    .map(result -> new Level(result.percent(), result.row().forgegraph().median(),
                            result.row().baseline().median()))
                    .toList();
            System.out.println("Break-even, " + kind + " case: " + breakEven(levels));
        }
        System.out.println("Seed for the realistic case: " + Benchmark.SEED);
        System.out.println("Wrote " + outDir.resolve("sweep.csv"));

        if (results.stream().anyMatch(result -> !result.row().correct())) {
            System.out.println("At least one row was WRONG.");
            System.exit(1);
        }
    }

    /**
     * The range of levels where ForgeGraph stops being faster than plain javac: from the last level it still won to
     * the first level where it did not (an equal time counts as not faster). It is a range between two measured
     * levels, never a number in between.
     */
    static String breakEven(List<Level> levels) {
        List<Level> byPercent = levels.stream().sorted(Comparator.comparingInt(Level::percent)).toList();
        for (int i = 0; i < byPercent.size(); i++) {
            Level level = byPercent.get(i);
            if (level.forgegraphMs() >= level.javacMs()) {
                if (i == 0) {
                    return "already slower at the lowest measured level, " + level.percent() + "%";
                }
                return "between " + byPercent.get(i - 1).percent() + "% and " + level.percent() + "%";
            }
        }
        return "never: ForgeGraph was faster at every measured level, up to "
                + byPercent.get(byPercent.size() - 1).percent() + "%";
    }

    private static List<Result> run() throws IOException, InterruptedException {
        Benchmark benchmark = new Benchmark();
        Path work = Files.createTempDirectory("forgegraph-sweep-");
        ProjectGenerator.Project project = ProjectGenerator.generate(work.resolve("project"), Benchmark.MODULES);
        System.out.println("== " + Benchmark.MODULES + " modules, " + project.sourceFiles().size()
                + " source files, seed " + Benchmark.SEED + ", in " + work);
        Benchmark.initialBuild(project.root());

        List<String> allModules = new ArrayList<>(project.dependencies().keySet());
        List<Result> results = new ArrayList<>();
        for (String kind : List.of(BEST, REALISTIC)) {
            for (int percent : PERCENTS) {
                int count = percent * Benchmark.MODULES / 100;
                List<String> picks = kind.equals(BEST)
                        ? ModulePicker.fewestDependentsFirst(project, count)
                        : ModulePicker.random(allModules, count, new Random(Benchmark.SEED));
                System.out.println(kind + " " + percent + "%: changing " + picks);

                Benchmark.Scenario scenario = new Benchmark.Scenario(kind + " " + percent + "%",
                        n -> {
                            for (String module : picks) {
                                ProjectGenerator.editCode(project, module, n);
                            }
                        },
                        project.expectedRebuild(picks));
                Benchmark.Stats javac = benchmark.baseline(project, work);
                System.out.println("  plain javac " + javac);
                results.add(new Result(kind, percent, picks.size(), benchmark.runScenario(project, work, scenario, javac)));
            }
        }
        Benchmark.deleteTree(work);
        return results;
    }
}
