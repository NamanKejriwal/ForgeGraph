package com.forgegraph.bench;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.function.ToLongFunction;

/**
 * "A day of coding": the 50 builds of {@link DaySchedule} on a project of 100 modules, once with ForgeGraph and once
 * with a plain {@code javac} of everything per build. The whole day is run 3 times, each on a fresh project, and the
 * median total is reported.
 *
 * <p>Before every build the scheduled modules get a real one-line code edit. Every ForgeGraph build is checked:
 * exit code, exactly the expected modules rebuilt, and artifacts equal to a clean build of a copy of the sources.
 *
 * <p>Usage: {@code java -cp target/test-classes:target/classes com.forgegraph.bench.DayBenchmark <outDir>}
 */
public final class DayBenchmark {

    private static final int DAYS = 3;

    private record Build(int step, String kind, int changed, int rebuilt, long forgegraphMs, long javacMs,
            boolean correct) {
    }

    public static void main(String[] args) throws Exception {
        if (args.length != 1) {
            System.err.println("Usage: DayBenchmark <outDir>");
            System.exit(2);
        }
        Benchmark.requireJar();
        Path outDir = Path.of(args[0]);

        List<List<Build>> days = runDays();

        List<String> raw = new ArrayList<>(List.of(
                "day,step,kind_of_edit,modules_changed,modules_rebuilt,forgegraph_ms,javac_ms,correct"));
        for (int day = 0; day < days.size(); day++) {
            for (Build build : days.get(day)) {
                raw.add((day + 1) + "," + build.step() + "," + build.kind() + "," + build.changed() + ","
                        + build.rebuilt() + "," + build.forgegraphMs() + "," + build.javacMs() + ","
                        + (build.correct() ? "yes" : "WRONG"));
            }
        }

        // One row per build: the median of that build over the 3 days.
        List<String> perBuild = new ArrayList<>(List.of(
                "step,kind_of_edit,modules_changed,modules_rebuilt,forgegraph_ms,javac_ms,correct"));
        List<Build> firstDay = days.get(0);
        for (int i = 0; i < firstDay.size(); i++) {
            int index = i;
            long forgegraph = Benchmark.Stats.of(days.stream().map(day -> day.get(index).forgegraphMs()).toList()).median();
            long javac = Benchmark.Stats.of(days.stream().map(day -> day.get(index).javacMs()).toList()).median();
            boolean correct = days.stream().allMatch(day -> day.get(index).correct());
            Build build = firstDay.get(i);
            perBuild.add(build.step() + "," + build.kind() + "," + build.changed() + "," + build.rebuilt() + ","
                    + forgegraph + "," + javac + "," + (correct ? "yes" : "WRONG"));
        }

        long forgegraphTotal = medianTotal(days, Build::forgegraphMs);
        long javacTotal = medianTotal(days, Build::javacMs);
        List<String> summary = new ArrayList<>();
        summary.add(summary(firstDay.size(), forgegraphTotal, javacTotal));
        for (int day = 0; day < days.size(); day++) {
            summary.add("day " + (day + 1) + ": ForgeGraph " + total(days.get(day), Build::forgegraphMs) + " ms, javac "
                    + total(days.get(day), Build::javacMs) + " ms");
        }
        summary.add("Seed: " + Benchmark.SEED);

        Files.createDirectories(outDir);
        Files.write(outDir.resolve("day-raw.csv"), raw);
        Files.write(outDir.resolve("day.csv"), perBuild);
        Files.write(outDir.resolve("summary.txt"), summary);

        System.out.println();
        perBuild.forEach(System.out::println);
        System.out.println();
        summary.forEach(System.out::println);
        System.out.println("Wrote day.csv, day-raw.csv and summary.txt in " + outDir);

        if (raw.stream().anyMatch(line -> line.endsWith(",WRONG"))) {
            System.out.println("At least one build was WRONG.");
            System.exit(1);
        }
    }

    /** One line: both totals, how many times faster ForgeGraph was, and the time it saved (or lost). */
    static String summary(int builds, long forgegraphMs, long javacMs) {
        double forgegraph = forgegraphMs / 1000.0;
        double javac = javacMs / 1000.0;
        double difference = javac - forgegraph;
        return String.format(Locale.ROOT, "%d builds: ForgeGraph %.1f s total vs plain javac %.1f s total (%.1f× / %.1f s %s)",
                builds, forgegraph, javac, javac / forgegraph, Math.abs(difference), difference >= 0 ? "saved" : "slower");
    }

    private static long total(List<Build> day, ToLongFunction<Build> time) {
        return day.stream().mapToLong(time).sum();
    }

    private static long medianTotal(List<List<Build>> days, ToLongFunction<Build> time) {
        return Benchmark.Stats.of(days.stream().map(day -> total(day, time)).toList()).median();
    }

    private static List<List<Build>> runDays() throws IOException, InterruptedException {
        List<List<Build>> days = new ArrayList<>();
        for (int day = 1; day <= DAYS; day++) {
            Path work = Files.createTempDirectory("forgegraph-day-");
            ProjectGenerator.Project project = ProjectGenerator.generate(work.resolve("project"), Benchmark.MODULES);
            // The same seed gives the same 50 builds every day.
            List<DaySchedule.Step> schedule = DaySchedule.build(project, Benchmark.SEED);
            if (day == 1) {
                schedule.forEach(step -> System.out.println("step " + step.number() + ": " + step.kind() + " " + step.modules()));
            }
            System.out.println("== day " + day + " of " + DAYS + ", " + Benchmark.MODULES + " modules, in " + work);
            days.add(runDay(project, work, schedule));
            Benchmark.deleteTree(work);
        }
        return days;
    }

    private static List<Build> runDay(ProjectGenerator.Project project, Path work, List<DaySchedule.Step> schedule)
            throws IOException, InterruptedException {
        // Start from a fully built, up-to-date project. This first build is not part of the day.
        Benchmark.initialBuild(project.root());

        List<Build> builds = new ArrayList<>();
        for (DaySchedule.Step step : schedule) {
            // The step number is the new value written into each edited line, so every edit really changes it.
            for (String module : step.modules()) {
                ProjectGenerator.editCode(project, module, step.number());
            }
            Set<String> expected = project.expectedRebuild(step.modules());

            Benchmark.Timed forgegraph = Benchmark.runForgeGraph(project.root());
            long javacMs = Benchmark.javacAll(project, work).millis();

            Set<String> rebuilt = BenchSupport.rebuiltTargets(forgegraph.output());
            boolean correct = forgegraph.exitCode() == 0 && rebuilt.equals(expected);
            if (!correct) {
                System.out.println("WRONG in step " + step.number() + ": exit " + forgegraph.exitCode() + ", rebuilt "
                        + rebuilt.size() + ", expected " + expected.size());
                forgegraph.output().forEach(line -> System.out.println("    " + line));
            }
            if (!Benchmark.matchesCleanBuild(project, work)) {
                correct = false;
                System.out.println("WRONG: artifacts after step " + step.number() + " differ from a clean build");
            }
            builds.add(new Build(step.number(), step.kind(), step.modules().size(), rebuilt.size(),
                    forgegraph.millis(), javacMs, correct));
            System.out.println("step " + step.number() + " (" + step.kind() + ", " + step.modules().size() + " edited, "
                    + rebuilt.size() + " rebuilt): ForgeGraph " + forgegraph.millis() + " ms, javac " + javacMs + " ms"
                    + (correct ? "" : "  WRONG"));
        }
        return builds;
    }
}
