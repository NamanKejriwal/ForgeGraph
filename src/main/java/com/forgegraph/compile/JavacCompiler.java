package com.forgegraph.compile;

import java.io.File;
import java.io.IOException;
import java.io.StringWriter;
import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import javax.tools.JavaCompiler;
import javax.tools.JavaFileObject;
import javax.tools.StandardJavaFileManager;
import javax.tools.ToolProvider;

/**
 * Runs the JDK's Java compiler inside the ForgeGraph JVM, through the {@code javax.tools} API. ForgeGraph only
 * orchestrates: it hands the compiler the sources, the classpath, the output directory and the configured flags,
 * and does not interpret Java in any way.
 *
 * <p>The options are the same as a {@code javac} command line would get:
 *
 * <pre>
 * &lt;configured flags&gt; -d &lt;outputDir&gt; -cp &lt;classpath&gt;   (and the sources as file objects)
 * </pre>
 *
 * <ul>
 *   <li><b>ForgeGraph's options come last.</b> javac honours the last {@code -d} and {@code -cp} it is given, so
 *       a {@code -d} or {@code -cp} inside the configured flags can neither redirect the output away from the
 *       staging directory nor replace the dependency classpath.</li>
 *   <li><b>{@code -cp} is always given.</b> Without it javac silently searches the current directory and the
 *       {@code CLASSPATH} environment variable, so a build could depend on files ForgeGraph knows nothing about.
 *       A target with no dependencies therefore gets its own output directory as the classpath, which is empty at
 *       the start of a compile.</li>
 *   <li><b>Output</b>: diagnostics are written in javac's usual format ({@code File.java:1: error: ...}) to a
 *       {@link StringWriter}, so a failed target shows the compiler's own words.</li>
 *   <li><b>Exit code</b>: 0 if the compile succeeded, 1 if it reported errors, 2 if javac rejected an option, 4 if
 *       code the compiler ran (an annotation processor) threw (the same codes the {@code javac} command uses).</li>
 * </ul>
 *
 * <p><b>Threads.</b> The scheduler calls {@link #compile} from several worker threads at once. The {@code javax.tools}
 * documentation does not promise that a compiler or a file manager may be used by several threads at the same time
 * (a {@code JavaFileManager} "is not required to support multi-threaded access"). So nothing is shared: every call
 * asks {@link ToolProvider#getSystemJavaCompiler()} for the compiler, creates its own file manager and closes it
 * when done. On JDK 21 each {@code getSystemJavaCompiler()} call happens to return a new compiler object, but the
 * documentation does not promise it, so nothing here relies on it: each compile gets its own task and its own file
 * manager.
 *
 * <p>Compiling in-process means compiles share the ForgeGraph JVM's memory, and a compile cannot be killed on its
 * own the way a separate {@code javac} process could.
 */
public final class JavacCompiler implements TargetCompiler {

    private final Supplier<JavaCompiler> compilerSource;

    public JavacCompiler() {
        this(ToolProvider::getSystemJavaCompiler);
    }

    /** For tests: where the compiler comes from. A supplier that returns {@code null} acts like a JRE. */
    JavacCompiler(Supplier<JavaCompiler> compilerSource) {
        this.compilerSource = compilerSource;
    }

    @Override
    public CompileResult compile(CompileRequest request) {
        List<String> options = optionsFor(request);
        List<String> command = commandFor(request, options);

        JavaCompiler compiler = compilerSource.get();
        if (compiler == null) {
            return new CompileResult(CompileResult.NOT_RUN,
                    "No Java compiler in this Java runtime: ForgeGraph needs a JDK, not a JRE", command);
        }

        StringWriter output = new StringWriter();
        try (StandardJavaFileManager fileManager = compiler.getStandardFileManager(null, null, null)) {
            Iterable<? extends JavaFileObject> sources = fileManager.getJavaFileObjectsFromPaths(request.sources());
            JavaCompiler.CompilationTask task;
            try {
                task = compiler.getTask(output, fileManager, null, options, null, sources);
            } catch (IllegalArgumentException e) {
                // getTask rejects an unknown option up front; the javac command exits with 2 for the same mistake.
                return new CompileResult(2, output + "error: " + e.getMessage() + "\n", command);
            }
            try {
                return new CompileResult(task.call() ? 0 : 1, output.toString(), command);
            } catch (RuntimeException e) {
                // call() throws if code run by the compiler, such as an annotation processor, throws. The javac
                // command exits with 4 in that case, so this is a failed compile, not a crash of ForgeGraph.
                return new CompileResult(4, output + "error: the compiler stopped: " + e.getMessage() + "\n", command);
            }
        } catch (IOException e) {
            // Only closing the file manager throws this, after the compile has finished.
            throw new UncheckedIOException("Cannot close the compiler's file manager", e);
        }
    }

    private static List<String> optionsFor(CompileRequest request) {
        List<String> options = new ArrayList<>(request.compilerFlags());
        options.add("-d");
        options.add(request.outputDir().toString());
        options.add("-cp");
        options.add(classpathOf(request));
        return options;
    }

    /** What the equivalent javac command line would be. Only for diagnostics and tests; nothing is executed. */
    private static List<String> commandFor(CompileRequest request, List<String> options) {
        List<String> command = new ArrayList<>();
        command.add("javac");
        command.addAll(options);
        request.sources().forEach(source -> command.add(source.toString()));
        return command;
    }

    private static String classpathOf(CompileRequest request) {
        if (request.classpath().isEmpty()) {
            return request.outputDir().toString();
        }
        return request.classpath().stream().map(Path::toString).collect(Collectors.joining(File.pathSeparator));
    }
}
