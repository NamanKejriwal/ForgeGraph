package com.forgegraph.audit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeFalse;

import com.forgegraph.cli.Cli;
import com.forgegraph.compile.TargetCompiler;
import com.forgegraph.engine.BuildEngine;
import com.forgegraph.engine.FakeCompiler;
import com.forgegraph.engine.TestProject;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * The command line's contract, checked for every command against every kind of project, sane or broken:
 * what the exit code means, which stream carries what, and what shape the text has. The exit code table is the
 * one documented in {@link Cli}.
 */
@Timeout(value = 120, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class CliContractAuditTest {

    enum Situation {
        NO_BUILD_JSON, INVALID_JSON, CYCLE, UNKNOWN_DEPENDENCY, MISSING_SOURCE_DIR, DUPLICATE_KEY, CASE_COLLISION,
        HEALTHY_UNBUILT, HEALTHY_BUILT, COMPILE_FAILURE, AFTER_EDIT, UNREADABLE_SOURCE
    }

    private static final List<List<String>> COMMANDS = List.of(
            List.of("run"), List.of("status"), List.of("clean"), List.of("init"),
            List.of("explain", "core"), List.of("explain", "nope"), List.of("affected", "core"), List.of("affected", "nope"),
            List.of(), List.of("bogus"), List.of("run", "extra"), List.of("explain"), List.of("--help"));

    private static final Set<String> CONFIG_BROKEN = Set.of("INVALID_JSON", "CYCLE", "UNKNOWN_DEPENDENCY", "DUPLICATE_KEY", "CASE_COLLISION");

    record Outcome(int code, String out, String err) {
    }

    static Stream<Arguments> everyCommandInEverySituation() {
        List<Arguments> all = new ArrayList<>();
        for (Situation situation : Situation.values()) {
            for (List<String> command : COMMANDS) {
                all.add(Arguments.of(situation, command));
            }
        }
        return all.stream();
    }

    /** Sets the project up and returns the compiler the command should run with. */
    private static TargetCompiler arrange(Situation situation, Path root) throws IOException {
        switch (situation) {
            case NO_BUILD_JSON -> { }
            case INVALID_JSON -> new TestProject(root).config("{ nope");
            case CYCLE -> new TestProject(root).targets("a", "b", "b", "a");
            case UNKNOWN_DEPENDENCY -> new TestProject(root).config(
                    "{\"targets\": [{\"name\": \"core\", \"sourceDirs\": [\"core\"], \"dependencies\": [\"ghost\"]}]}");
            case MISSING_SOURCE_DIR -> new TestProject(root).config(
                    "{\"targets\": [{\"name\": \"core\", \"sourceDirs\": [\"not-there\"]}]}");
            case DUPLICATE_KEY -> new TestProject(root).config(
                    "{\"targets\": [{\"name\": \"core\", \"sourceDirs\": [\"a\"], \"sourceDirs\": [\"b\"]}]}");
            case CASE_COLLISION -> new TestProject(root).config(
                    "{\"targets\": [{\"name\": \"Core\", \"sourceDirs\": [\"a\"]}, {\"name\": \"core\", \"sourceDirs\": [\"b\"]}]}");
            case HEALTHY_UNBUILT -> TestProject.chain(root);
            case HEALTHY_BUILT -> {
                TestProject.chain(root);
                new BuildEngine(root, FakeCompiler.succeeding(), 2).run();
            }
            case COMPILE_FAILURE -> {
                TestProject.chain(root);
                new BuildEngine(root, FakeCompiler.failingFor("model"), 2).run();
                return FakeCompiler.failingFor("model");
            }
            case AFTER_EDIT -> {
                TestProject project = TestProject.chain(root);
                new BuildEngine(root, FakeCompiler.succeeding(), 2).run();
                project.edit("model", "class model { int changed; }");
            }
            case UNREADABLE_SOURCE -> {
                TestProject project = TestProject.chain(root);
                Files.setPosixFilePermissions(project.sourceFile("core"), Set.of());
            }
        }
        return FakeCompiler.succeeding();
    }

    private static Outcome cli(Path root, TargetCompiler compiler, List<String> args) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int code = new Cli(new BuildEngine(root, compiler, 4), new PrintStream(out, true, StandardCharsets.UTF_8),
                new PrintStream(err, true, StandardCharsets.UTF_8)).run(args.toArray(new String[0]));
        return new Outcome(code, out.toString(StandardCharsets.UTF_8), err.toString(StandardCharsets.UTF_8));
    }

    /** The exit code the documented table gives for this command in this situation. */
    static int expectedCode(Situation situation, List<String> args) {
        String command = args.isEmpty() ? "" : args.get(0);
        boolean isUsageError = args.isEmpty()
                || !Set.of("init", "run", "clean", "status", "explain", "affected").contains(command)
                || (Set.of("init", "run", "clean", "status").contains(command) && args.size() > 1)
                || (Set.of("explain", "affected").contains(command) && args.size() != 2);
        if (isUsageError) {
            return Cli.EXIT_INVALID;
        }
        boolean configBroken = situation == Situation.NO_BUILD_JSON || CONFIG_BROKEN.contains(situation.name());
        boolean unknownTarget = args.size() == 2 && args.get(1).equals("nope");
        return switch (command) {
            case "status", "clean" -> Cli.EXIT_OK;
            case "init" -> situation == Situation.NO_BUILD_JSON ? Cli.EXIT_OK : Cli.EXIT_INVALID;
            case "run" -> configBroken || situation == Situation.MISSING_SOURCE_DIR ? Cli.EXIT_INVALID
                    : situation == Situation.UNREADABLE_SOURCE ? Cli.EXIT_UNEXPECTED
                    : situation == Situation.COMPILE_FAILURE ? Cli.EXIT_BUILD_FAILED : Cli.EXIT_OK;
            case "explain" -> configBroken || situation == Situation.MISSING_SOURCE_DIR || unknownTarget ? Cli.EXIT_INVALID
                    : situation == Situation.UNREADABLE_SOURCE ? Cli.EXIT_UNEXPECTED : Cli.EXIT_OK;
            case "affected" -> configBroken || unknownTarget ? Cli.EXIT_INVALID : Cli.EXIT_OK;
            default -> throw new AssertionError(command);
        };
    }

    private static final Pattern SUMMARY = Pattern.compile("Summary: (\\d+) rebuilt, (\\d+) skipped, (\\d+) failed, (\\d+) blocked\n$");

    @ParameterizedTest(name = "{0}: build {1}")
    @MethodSource("everyCommandInEverySituation")
    void everyCommandInEverySituationKeepsTheContract(Situation situation, List<String> args, @TempDir Path root) throws IOException {
        TargetCompiler compiler = arrange(situation, root);
        if (situation == Situation.UNREADABLE_SOURCE) {
            assumeFalse(Files.isReadable(root.resolve("core/src/S.java")), "running with privileges that ignore file permissions");
        }

        Outcome result = cli(root, compiler, args); // must return, never throw

        // ---- the exit code says what happened ----
        assertEquals(expectedCode(situation, args), result.code(), situation + " / " + args + "\nout=" + result.out() + "\nerr=" + result.err());

        // ---- which stream carries what ----
        switch (result.code()) {
            case Cli.EXIT_OK -> assertEquals("", result.err(), "success prints nothing on the error stream");
            case Cli.EXIT_BUILD_FAILED -> {
                assertEquals("", result.err(), "a build failure is part of the report on standard output");
                Matcher summary = SUMMARY.matcher(result.out());
                assertTrue(summary.find(), "a failed build ends with its summary: " + result.out());
                assertTrue(Integer.parseInt(summary.group(3)) + Integer.parseInt(summary.group(4)) > 0,
                        "and the summary must show why it failed");
            }
            case Cli.EXIT_INVALID, Cli.EXIT_UNEXPECTED -> {
                assertEquals("", result.out(), "an error prints nothing on standard output");
                assertTrue(result.err().startsWith("Error: "), result.err());
            }
            default -> throw new AssertionError("unexpected exit code " + result.code());
        }

        // ---- the shape of the text ----
        for (String stream : List.of(result.out(), result.err())) {
            assertTrue(stream.isEmpty() || stream.endsWith("\n"), "output ends with a line feed");
            assertFalse(stream.contains("\r"), "line feeds only, on every platform");
            assertFalse(stream.contains("Exception in thread") || stream.contains("\tat com.forgegraph"), "no stack trace ever reaches the user");
            assertFalse(stream.contains("java.lang.") || stream.contains("java.io."), "no Java class names leak into messages: " + stream);
            assertTrue(stream.chars().allMatch(c -> c == '\n' || (c >= 32 && c < 127)), "plain ASCII: " + stream);
        }
        if (result.code() == Cli.EXIT_INVALID && args.size() != 1 && expectedUsage(args)) {
            assertTrue(result.err().contains("Usage: build <command>"), "a usage error shows the usage");
        }
    }

    private static boolean expectedUsage(List<String> args) {
        return args.isEmpty() || !Set.of("init", "run", "clean", "status", "explain", "affected").contains(args.get(0))
                || args.size() > 2 || args.get(0).equals("run");
    }

    /** Only the commands that change nothing, so that repeating them must give identical results. */
    static Stream<Arguments> readOnlyCommandsInEverySituation() {
        return everyCommandInEverySituation().filter(arguments -> {
            List<?> args = (List<?>) arguments.get()[1];
            return !args.isEmpty() && Set.of("status", "explain", "affected").contains(args.get(0));
        });
    }

    @ParameterizedTest(name = "{0}: build {1}")
    @MethodSource("readOnlyCommandsInEverySituation")
    void repeatingAReadOnlyCommandPrintsTheSameThing(Situation situation, List<String> args, @TempDir Path root) throws IOException {
        TargetCompiler compiler = arrange(situation, root);
        if (situation == Situation.UNREADABLE_SOURCE) {
            assumeFalse(Files.isReadable(root.resolve("core/src/S.java")), "running with privileges that ignore file permissions");
        }

        Outcome first = cli(root, compiler, args);
        for (int i = 0; i < 4; i++) {
            assertEquals(first, cli(root, compiler, args), "repetition " + i);
        }
    }

    @Test
    void aBuildThatIsAlreadyUpToDatePrintsTheSameReportEveryTimeAndExitsWithZero(@TempDir Path root) throws IOException {
        arrange(Situation.HEALTHY_BUILT, root);

        Outcome first = cli(root, FakeCompiler.succeeding(), List.of("run"));
        for (int i = 0; i < 6; i++) {
            assertEquals(first, cli(root, FakeCompiler.succeeding(), List.of("run")), "run " + i);
        }
        assertEquals(Cli.EXIT_OK, first.code());
    }

    @Test
    void aFailingBuildPrintsTheSameReportEveryTimeAndExitsWithOne(@TempDir Path root) throws IOException {
        TargetCompiler failing = arrange(Situation.COMPILE_FAILURE, root);

        Outcome first = cli(root, failing, List.of("run"));
        for (int i = 0; i < 6; i++) {
            assertEquals(first, cli(root, FakeCompiler.failingFor("model"), List.of("run")), "run " + i);
        }
        assertEquals(Cli.EXIT_BUILD_FAILED, first.code());
    }

    @Test
    void theHelpTextNamesExactlyTheSixCommandsOfTheSpecificationAndNothingElse(@TempDir Path root) {
        Outcome result = cli(root, FakeCompiler.succeeding(), List.of());

        List<String> commands = result.err().lines()
                .filter(line -> line.startsWith("  ") && !line.startsWith("   "))
                .map(line -> line.trim().split("\\s+")[0])
                .toList();
        assertEquals(List.of("init", "run", "clean", "status", "explain", "affected"), commands);
    }
}
