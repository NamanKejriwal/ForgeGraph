package com.forgegraph.compile;

import java.util.List;

/**
 * What happened when a compiler was run. A failure is reported as a result, never as an exception, so the
 * caller always has the compiler's own words to show.
 *
 * @param exitCode {@code 0} for success; for a failed compile, the exit code the {@code javac} command would have
 *                 given; {@link #NOT_RUN} if there was no compiler to run
 * @param output   the compiler's diagnostics, in the order it reported them. If there was no compiler to run,
 *                 this is the reason instead.
 * @param command  the equivalent {@code javac} command line: the options given to the compiler, then the sources.
 *                 For diagnostics only; nothing is executed.
 */
public record CompileResult(int exitCode, String output, List<String> command) {

    /** Exit code used when there was no compiler to run (for example, ForgeGraph is running on a JRE). */
    public static final int NOT_RUN = -1;

    public CompileResult {
        command = List.copyOf(command);
    }

    public boolean succeeded() {
        return exitCode == 0;
    }

    /** True if the compiler ran, whether or not it accepted the sources; false if there was no compiler to run. */
    public boolean compilerRan() {
        return exitCode != NOT_RUN;
    }
}
