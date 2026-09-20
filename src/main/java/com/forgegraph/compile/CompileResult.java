package com.forgegraph.compile;

import java.util.List;

/**
 * What happened when a compiler was run. A failure is reported as a result, never as an exception, so the
 * caller always has the compiler's own words to show.
 *
 * @param exitCode {@code 0} for success; the compiler's exit code for a failed compile; {@link #NOT_RUN} if
 *                 the compiler could not be started at all
 * @param output   everything the compiler printed, standard output and standard error together, in the order
 *                 printed. If the compiler could not be started, this is the reason instead.
 * @param command  the command line that was run (or attempted), for diagnostics
 */
public record CompileResult(int exitCode, String output, List<String> command) {

    /** Exit code used when the compiler process could not be started or waited for. */
    public static final int NOT_RUN = -1;

    public CompileResult {
        command = List.copyOf(command);
    }

    public boolean succeeded() {
        return exitCode == 0;
    }

    /** True if the compiler ran and rejected the sources, as opposed to never running. */
    public boolean compilerRan() {
        return exitCode != NOT_RUN;
    }
}
