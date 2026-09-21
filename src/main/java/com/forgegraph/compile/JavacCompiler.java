package com.forgegraph.compile;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Collectors;

/**
 * Runs the system {@code javac} through {@link ProcessBuilder}. ForgeGraph only orchestrates: it hands the
 * compiler the sources, the classpath, the output directory and the configured flags, and does not interpret
 * Java in any way.
 *
 * <p>The command is
 *
 * <pre>
 * javac &lt;configured flags&gt; -d &lt;outputDir&gt; -cp &lt;classpath&gt; @&lt;file listing the sources&gt;
 * </pre>
 *
 * <ul>
 *   <li><b>ForgeGraph's options come last.</b> javac honours the last {@code -d} and {@code -cp} it is given, so
 *       a {@code -d} or {@code -cp} inside the configured flags can neither redirect the output away from the
 *       staging directory nor replace the dependency classpath.</li>
 *   <li><b>{@code -cp} is always given.</b> Without it javac silently searches the current directory and the
 *       {@code CLASSPATH} environment variable, so a build could depend on files ForgeGraph knows nothing about.
 *       (An empty {@code -cp ""} has the same problem.) A target with no dependencies therefore gets its own
 *       output directory as the classpath, which is empty at the start of a compile.</li>
 *   <li><b>Sources go through an argument file</b> ({@code @file}, which javac supports for this purpose), so the
 *       number of source files cannot exceed the operating system's command-line limit. Paths are quoted and
 *       escaped. The file is deleted afterwards, and also if the JVM is interrupted while compiling.</li>
 *   <li><b>Output</b> is standard output and standard error merged, read to the end before waiting for the
 *       process, so a chatty compiler can never block on a full pipe.</li>
 * </ul>
 */
public final class JavacCompiler implements TargetCompiler {

    private final String javac;

    /** Uses the {@code javac} found on the {@code PATH}. */
    public JavacCompiler() {
        this("javac");
    }

    /** @param javacExecutable the name or path of the compiler executable to run */
    public JavacCompiler(String javacExecutable) {
        this.javac = javacExecutable;
    }

    @Override
    public CompileResult compile(CompileRequest request) {
        Path argumentFile = null;
        List<String> command = new ArrayList<>();
        try {
            argumentFile = Files.createTempFile("forgegraph-sources-", ".args");
            // The finally below removes it, but a build interrupted mid-compile (Ctrl-C, SIGTERM) never reaches it.
            // The JVM's shutdown hooks do run then, and this makes them remove the file too.
            argumentFile.toFile().deleteOnExit();
            Files.write(argumentFile, sourceLines(request.sources()), StandardCharsets.UTF_8);
            command = commandFor(request, argumentFile);

            Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
            process.getOutputStream().close(); // javac reads nothing from standard input
            String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            return new CompileResult(process.waitFor(), output, command);
        } catch (IOException e) {
            return new CompileResult(CompileResult.NOT_RUN, "Could not run '" + javac + "': " + e.getMessage(), command);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new CompileResult(CompileResult.NOT_RUN, "Interrupted while running '" + javac + "'", command);
        } finally {
            deleteQuietly(argumentFile);
        }
    }

    private List<String> commandFor(CompileRequest request, Path argumentFile) {
        List<String> command = new ArrayList<>();
        command.add(javac);
        command.addAll(request.compilerFlags());
        command.add("-d");
        command.add(request.outputDir().toString());
        command.add("-cp");
        command.add(classpathOf(request));
        command.add("@" + argumentFile);
        return command;
    }

    private static String classpathOf(CompileRequest request) {
        if (request.classpath().isEmpty()) {
            return request.outputDir().toString();
        }
        return request.classpath().stream().map(Path::toString).collect(Collectors.joining(File.pathSeparator));
    }

    /** One quoted source path per line; inside quotes javac's argument files treat {@code \} and {@code "} specially. */
    private static List<String> sourceLines(List<Path> sources) {
        return sources.stream()
                .map(path -> "\"" + path.toString().replace("\\", "\\\\").replace("\"", "\\\"") + "\"")
                .toList();
    }

    private static void deleteQuietly(Path file) {
        if (file != null) {
            try {
                Files.deleteIfExists(file);
            } catch (IOException ignored) {
                // A leftover temporary file is harmless and lives in the system temp directory.
            }
        }
    }
}
