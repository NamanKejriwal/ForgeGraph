package com.forgegraph.scan;

import java.nio.file.Path;
import java.util.Objects;

/**
 * A discovered {@code .java} source file.
 *
 * @param relativePath path relative to the project root, always {@code /}-separated (e.g. {@code core/src/A.java});
 *                     this is what gets fingerprinted, so it must not depend on the operating system
 * @param absolutePath where to read the file from
 */
public record SourceFile(String relativePath, Path absolutePath) {

    public SourceFile {
        Objects.requireNonNull(relativePath, "relativePath");
        Objects.requireNonNull(absolutePath, "absolutePath");
    }
}
