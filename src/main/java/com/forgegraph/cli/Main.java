package com.forgegraph.cli;

import com.forgegraph.engine.BuildEngine;
import java.nio.file.Path;

/**
 * Program entry point: runs the command on the project in the current directory and exits with its code.
 * All behaviour is in {@link Cli}, which can be tested without starting a process. The packaged program is the
 * runnable jar {@code target/forgegraph.jar}; the usage text and the specification call the program {@code build}.
 */
public final class Main {

    private Main() {
    }

    public static void main(String[] args) {
        Path projectRoot = Path.of("").toAbsolutePath();
        int exitCode = new Cli(BuildEngine.forProject(projectRoot), System.out, System.err).run(args);
        System.exit(exitCode);
    }
}
