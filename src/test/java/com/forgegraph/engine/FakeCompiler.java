package com.forgegraph.engine;

import com.forgegraph.compile.CompileRequest;
import com.forgegraph.compile.CompileResult;
import com.forgegraph.compile.TargetCompiler;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.stream.Stream;

/**
 * A compiler that needs no javac. By default it "compiles" each source file into a {@code .class} file next to
 * the others in the output directory whose content mirrors the source, so a changed source gives a changed
 * artifact. Tests can make it fail, fail after writing partial output, or throw.
 */
public final class FakeCompiler implements TargetCompiler {

    private final Function<CompileRequest, CompileResult> behavior;
    private final List<CompileRequest> requests = Collections.synchronizedList(new ArrayList<>());
    private final List<List<String>> outputDirListingsAtStart = Collections.synchronizedList(new ArrayList<>());

    private FakeCompiler(Function<CompileRequest, CompileResult> behavior) {
        this.behavior = behavior;
    }

    public static FakeCompiler succeeding() {
        return new FakeCompiler(request -> {
            writeClassFiles(request);
            return new CompileResult(0, "", List.of("fake-javac"));
        });
    }

    /** Writes a partial class file first, as a compiler that dies half way would, then reports errors. */
    public static FakeCompiler failingAfterPartialOutput(String diagnostics) {
        return new FakeCompiler(request -> {
            write(request.outputDir().resolve("Partial.class"), "half written");
            return new CompileResult(1, diagnostics, List.of("fake-javac"));
        });
    }

    public static FakeCompiler failing(int exitCode, String diagnostics) {
        return new FakeCompiler(request -> new CompileResult(exitCode, diagnostics, List.of("fake-javac")));
    }

    /**
     * Compiles like {@link #succeeding()}, except for the named targets, whose compilation fails after writing
     * partial output. The target is read back from the staging directory it was asked to write into.
     */
    public static FakeCompiler failingFor(String... targets) {
        Set<String> failing = Set.of(targets);
        return new FakeCompiler(request -> {
            if (failing.contains(targetOf(request))) {
                write(request.outputDir().resolve("Partial.class"), "half written");
                return new CompileResult(
                        1, targetOf(request) + "/src/S0.java:1: error: simulated failure\n1 error\n", List.of("fake-javac"));
            }
            writeClassFiles(request);
            return new CompileResult(0, "", List.of("fake-javac"));
        });
    }

    /** Compiles like {@link #succeeding()} after running {@code before}, which may block or record. */
    public static FakeCompiler succeedingAfter(Consumer<String> before) {
        return new FakeCompiler(request -> {
            before.accept(targetOf(request));
            writeClassFiles(request);
            return new CompileResult(0, "", List.of("fake-javac"));
        });
    }

    /** The target a request belongs to: its output is the target's own staging directory. */
    public static String targetOf(CompileRequest request) {
        return request.outputDir().getFileName().toString();
    }

    public static FakeCompiler of(Function<CompileRequest, CompileResult> behavior) {
        return new FakeCompiler(behavior);
    }

    @Override
    public CompileResult compile(CompileRequest request) {
        requests.add(request);
        outputDirListingsAtStart.add(listing(request.outputDir()));
        return behavior.apply(request);
    }

    public List<CompileRequest> requests() {
        return List.copyOf(requests);
    }

    public CompileRequest lastRequest() {
        return requests.get(requests.size() - 1);
    }

    /** What was in the output directory each time compile() was entered. */
    public List<List<String>> outputDirListingsAtStart() {
        return List.copyOf(outputDirListingsAtStart);
    }

    private static void writeClassFiles(CompileRequest request) {
        for (Path source : request.sources()) {
            try {
                String name = source.getFileName().toString().replaceFirst("\\.java$", ".class");
                write(request.outputDir().resolve(name), "compiled: " + Files.readString(source));
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }
    }

    private static void write(Path file, String content) {
        try {
            Files.createDirectories(file.getParent());
            Files.writeString(file, content);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static List<String> listing(Path dir) {
        if (!Files.isDirectory(dir)) {
            return List.of("<missing>");
        }
        try (Stream<Path> entries = Files.list(dir)) {
            return entries.map(p -> p.getFileName().toString()).sorted().toList();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
