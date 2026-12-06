package com.forgegraph.bench;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Stream;

/** Small helpers shared by the benchmark and its correctness test. */
public final class BenchSupport {

    private BenchSupport() {
    }

    /** The target names on the "REBUILT" lines of a ForgeGraph run report. */
    public static Set<String> rebuiltTargets(List<String> reportLines) {
        Set<String> rebuilt = new TreeSet<>();
        for (String line : reportLines) {
            if (line.startsWith("REBUILT ")) {
                rebuilt.add(line.trim().split("\\s+")[1]);
            }
        }
        return rebuilt;
    }

    /** True if both folders hold the same relative file paths with byte-for-byte equal contents. */
    public static boolean sameTree(Path a, Path b) throws IOException {
        List<Path> filesA = relativeFiles(a);
        if (!filesA.equals(relativeFiles(b))) {
            return false;
        }
        for (Path file : filesA) {
            if (!Arrays.equals(Files.readAllBytes(a.resolve(file)), Files.readAllBytes(b.resolve(file)))) {
                return false;
            }
        }
        return true;
    }

    /** Copies a project's build.json and sources, but not its .forgegraph cache. */
    public static void copySources(Path from, Path to) throws IOException {
        try (Stream<Path> paths = Files.walk(from)) {
            for (Path path : paths.toList()) {
                Path relative = from.relativize(path);
                if (relative.startsWith(".forgegraph")) {
                    continue;
                }
                Path target = to.resolve(relative.toString());
                if (Files.isDirectory(path)) {
                    Files.createDirectories(target);
                } else {
                    Files.copy(path, target);
                }
            }
        }
    }

    private static List<Path> relativeFiles(Path root) throws IOException {
        try (Stream<Path> paths = Files.walk(root)) {
            return paths.filter(Files::isRegularFile).map(root::relativize).sorted().toList();
        }
    }
}
