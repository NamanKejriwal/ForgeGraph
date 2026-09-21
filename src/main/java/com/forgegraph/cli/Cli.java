package com.forgegraph.cli;

import com.forgegraph.config.ConfigException;
import com.forgegraph.engine.BuildEngine;
import com.forgegraph.engine.CacheStatus;
import com.forgegraph.engine.CleanResult;
import com.forgegraph.engine.PlanningException;
import com.forgegraph.engine.RunResult;
import com.forgegraph.exec.SchedulerInterruptedException;
import com.forgegraph.explain.Explainer;
import com.forgegraph.graph.GraphException;
import com.forgegraph.scan.ScanException;
import java.io.PrintStream;
import java.io.UncheckedIOException;
import java.util.List;
import java.util.function.IntSupplier;
import java.util.function.ToIntFunction;

/**
 * The command-line interface: parses a command, runs it on a {@link BuildEngine}, prints the result and returns
 * the process exit code. It does no building or explaining of its own.
 *
 * <pre>
 * build init                 create a scaffold build.json
 * build run                  build the project incrementally
 * build clean                delete the .forgegraph cache and outputs
 * build status               show the cache size and the recorded build metadata
 * build explain &lt;target&gt;    say why a target would be rebuilt or skipped
 * build affected &lt;target&gt;   list the targets downstream of a target
 * </pre>
 *
 * <p>Normal output goes to the output stream and errors to the error stream. Nothing printed depends on timing,
 * threads or the machine, so the same project in the same state always prints the same text.
 */
public final class Cli {

    /** Everything went as asked. */
    public static final int EXIT_OK = 0;

    /** The build ran and at least one target failed or was blocked. */
    public static final int EXIT_BUILD_FAILED = 1;

    /** Bad command line, invalid {@code build.json}, a cycle or unknown target, or unusable source directories. */
    public static final int EXIT_INVALID = 2;

    /** Something unexpected went wrong, such as a file that could not be read or written. */
    public static final int EXIT_UNEXPECTED = 3;

    /** The build was interrupted (the shell convention for SIGINT). */
    public static final int EXIT_INTERRUPTED = 130;

    private static final String USAGE = """
            Usage: build <command> [argument]

            Commands:
              init                Create a scaffold build.json
              run                 Build the project incrementally
              clean               Delete the .forgegraph cache and outputs
              status              Show the cache size and recorded build metadata
              explain <target>    Explain why a target would be rebuilt or skipped
              affected <target>   List the targets that depend on a target
            """;

    private static final int FINGERPRINT_PREFIX = 12;

    private final BuildEngine engine;
    private final PrintStream out;
    private final PrintStream err;

    public Cli(BuildEngine engine, PrintStream out, PrintStream err) {
        this.engine = engine;
        this.out = out;
        this.err = err;
    }

    /** Runs one command and returns the exit code. Never throws. */
    public int run(String... args) {
        try {
            return dispatch(args);
        } catch (UsageException e) {
            error(e.getMessage());
            err.print(USAGE);
            return EXIT_INVALID;
        } catch (ConfigException | GraphException | ScanException | PlanningException e) {
            error(e.getMessage());
            return EXIT_INVALID;
        } catch (SchedulerInterruptedException e) {
            error("Build interrupted");
            return EXIT_INTERRUPTED;
        } catch (UncheckedIOException e) {
            error("I/O error: " + e.getMessage() + (e.getCause() == null ? "" : " (" + e.getCause() + ")"));
            return EXIT_UNEXPECTED;
        } catch (RuntimeException e) {
            error("Unexpected error: " + e);
            return EXIT_UNEXPECTED;
        } finally {
            out.flush();
            err.flush();
        }
    }

    private int dispatch(String[] args) {
        if (args.length == 0) {
            throw new UsageException("No command given");
        }
        String command = args[0];
        return switch (command) {
            case "init" -> noArguments(command, args, this::init);
            case "run" -> noArguments(command, args, this::runBuild);
            case "clean" -> noArguments(command, args, this::clean);
            case "status" -> noArguments(command, args, this::status);
            case "explain" -> oneTarget(command, args, this::explain);
            case "affected" -> oneTarget(command, args, this::affected);
            default -> throw new UsageException("Unknown command '" + command + "'");
        };
    }

    // ---- commands ----

    private int init() {
        engine.init();
        println(out, "Created " + BuildEngine.CONFIG_FILE_NAME
                + ". Put your Java sources under src/ and run 'build run'.");
        return EXIT_OK;
    }

    private int runBuild() {
        RunResult result = engine.run();
        Explainer.runReport(result.reports()).forEach(line -> println(out, line));
        return result.succeeded() ? EXIT_OK : EXIT_BUILD_FAILED;
    }

    private int clean() {
        CleanResult result = engine.clean();
        println(out, result.removed()
                ? "Removed " + BuildEngine.CACHE_DIR_NAME + " (" + result.filesRemoved() + " "
                        + (result.filesRemoved() == 1 ? "file" : "files") + ")"
                : "Nothing to clean: " + BuildEngine.CACHE_DIR_NAME + " does not exist");
        return EXIT_OK;
    }

    private int status() {
        CacheStatus status = engine.status();
        println(out, "Cache directory: " + BuildEngine.CACHE_DIR_NAME
                + (status.cacheDirExists() ? "" : " (not created yet)"));
        println(out, "Cache size: " + status.bytes() + " bytes in " + status.files() + " "
                + (status.files() == 1 ? "file" : "files"));
        println(out, "Recorded targets: " + status.targets().size());

        int width = status.targets().stream().mapToInt(target -> target.name().length()).max().orElse(0);
        for (CacheStatus.Target target : status.targets()) {
            println(out, "  " + pad(target.name(), width) + "  " + target.lastStatus()
                    + "  artifact " + (target.artifactValid() ? "ok" : "MISSING")
                    + "  fingerprint " + target.fingerprint().substring(0, Math.min(FINGERPRINT_PREFIX, target.fingerprint().length())));
        }
        return EXIT_OK;
    }

    private int explain(String target) {
        Explainer.plannedTrace(engine.planFor(target), target).forEach(line -> println(out, line));
        return EXIT_OK;
    }

    private int affected(String target) {
        List<String> affected = engine.affected(target);
        if (affected.isEmpty()) {
            println(out, "No targets depend on '" + target + "'");
        } else {
            println(out, "Targets affected by '" + target + "':");
            affected.forEach(name -> println(out, "  " + name));
        }
        return EXIT_OK;
    }

    // ---- argument checking ----

    private int noArguments(String command, String[] args, IntSupplier action) {
        if (args.length > 1) {
            throw new UsageException("'" + command + "' takes no arguments, but got '" + args[1] + "'");
        }
        return action.getAsInt();
    }

    private int oneTarget(String command, String[] args, ToIntFunction<String> action) {
        if (args.length < 2) {
            throw new UsageException("'" + command + "' needs a target name");
        }
        if (args.length > 2) {
            throw new UsageException("'" + command + "' takes one target, but got extra argument '" + args[2] + "'");
        }
        return action.applyAsInt(args[1]);
    }

    // ---- output ----

    private void error(String message) {
        println(err, "Error: " + message);
    }

    /** Always a plain line feed, so output is byte-for-byte the same on every platform. */
    private static void println(PrintStream stream, String line) {
        stream.print(line + "\n");
    }

    private static String pad(String text, int width) {
        return text + " ".repeat(Math.max(0, width - text.length()));
    }

    /** A command line that cannot be understood; reported together with the usage text. */
    private static final class UsageException extends RuntimeException {
        UsageException(String message) {
            super(message);
        }
    }
}
