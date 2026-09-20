package com.forgegraph.compile;

import java.nio.file.Path;
import java.util.List;

/**
 * Everything needed to compile one target. All paths must be absolute, so that a compile never depends on the
 * working directory of the process.
 *
 * @param sources       the {@code .java} files to compile, in the order they are passed to the compiler; not empty
 * @param classpath     class directories the sources may depend on; may be empty
 * @param outputDir     where the compiler writes {@code .class} files
 * @param compilerFlags extra compiler flags, in order; must not be blank
 */
public record CompileRequest(List<Path> sources, List<Path> classpath, Path outputDir, List<String> compilerFlags) {

    public CompileRequest {
        sources = List.copyOf(sources);
        classpath = List.copyOf(classpath);
        compilerFlags = List.copyOf(compilerFlags);
        if (outputDir == null) {
            throw new IllegalArgumentException("outputDir must not be null");
        }
        if (sources.isEmpty()) {
            throw new IllegalArgumentException("There are no source files to compile");
        }
        requireAbsolute(sources, "source file");
        requireAbsolute(classpath, "classpath entry");
        requireAbsolute(List.of(outputDir), "output directory");
        for (String flag : compilerFlags) {
            if (flag.isBlank()) {
                throw new IllegalArgumentException("Compiler flags must not be blank");
            }
        }
    }

    private static void requireAbsolute(List<Path> paths, String what) {
        for (Path path : paths) {
            if (!path.isAbsolute()) {
                throw new IllegalArgumentException("The " + what + " must be an absolute path: " + path);
            }
        }
    }
}
