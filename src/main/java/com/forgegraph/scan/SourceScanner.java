package com.forgegraph.scan;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Stream;

/**
 * Finds the {@code .java} files under a target's source directories.
 *
 * <p>Only file names are inspected. Nothing is parsed, so imports, packages and types are never analysed.
 * The result does not depend on the order the filesystem lists entries in: files are collected by their
 * normalized relative path in a sorted map, which also removes duplicates when source directories overlap.
 */
public final class SourceScanner {

    private static final String JAVA_EXTENSION = ".java";

    private SourceScanner() {
    }

    /**
     * @param projectRoot the directory that source directories and reported relative paths are relative to
     * @param sourceDirs  source directories as written in the configuration, relative to {@code projectRoot}
     * @return every {@code .java} file below the source directories, without duplicates,
     *         sorted by relative path; empty if there are none
     * @throws ScanException if any source directory is missing, is not a directory, or lies outside the project
     *                       root (all such directories are reported together)
     */
    public static List<SourceFile> scan(Path projectRoot, List<String> sourceDirs) {
        Path root = projectRoot.toAbsolutePath().normalize();
        List<Path> directories = resolveDirectories(root, sourceDirs);

        Map<String, SourceFile> byRelativePath = new TreeMap<>();
        for (Path directory : directories) {
            try (Stream<Path> paths = Files.walk(directory)) {
                paths.filter(SourceScanner::isJavaSource).forEach(path -> {
                    String relativePath = relativePath(root, path);
                    byRelativePath.putIfAbsent(relativePath, new SourceFile(relativePath, path));
                });
            } catch (IOException | UncheckedIOException e) {
                throw new ScanException("Cannot scan source directory " + directory + ": " + e.getMessage(), e);
            }
        }
        return List.copyOf(byRelativePath.values());
    }

    /** Resolves every directory up front so that all problems are reported in a single error. */
    private static List<Path> resolveDirectories(Path root, List<String> sourceDirs) {
        List<Path> directories = new ArrayList<>();
        List<String> problems = new ArrayList<>();
        for (String sourceDir : sourceDirs) {
            Path resolved = root.resolve(sourceDir).normalize();
            if (!resolved.startsWith(root)) {
                problems.add(sourceDir + " (outside the project root)");
            } else if (!Files.exists(resolved)) {
                problems.add(sourceDir + " (does not exist)");
            } else if (!Files.isDirectory(resolved)) {
                problems.add(sourceDir + " (not a directory)");
            } else {
                directories.add(resolved);
            }
        }
        if (!problems.isEmpty()) {
            throw new ScanException("Invalid source directories: " + String.join("; ", problems));
        }
        return directories;
    }

    private static boolean isJavaSource(Path path) {
        return path.getFileName().toString().endsWith(JAVA_EXTENSION) && Files.isRegularFile(path);
    }

    /** Joins the path elements with {@code /} so the result is the same on every operating system. */
    private static String relativePath(Path root, Path file) {
        StringBuilder normalized = new StringBuilder();
        for (Path element : root.relativize(file)) {
            if (normalized.length() > 0) {
                normalized.append('/');
            }
            normalized.append(element);
        }
        return normalized.toString();
    }
}
