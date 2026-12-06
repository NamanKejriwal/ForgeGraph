package com.forgegraph.bench;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Writes a fake Java project for the benchmark: a build.json plus source files.
 *
 * <p>Shape: the targets are split into {@value #LAYERS} layers of equal width. Target number i is in layer
 * {@code i / width} at position {@code i % width}. A target in layer k (k >= 1) at position j depends on the targets
 * at positions j and (j + 1) % width in layer k - 1. Every target has {@value #CLASSES} classes, and its last class
 * calls into each dependency, so javac really needs the dependencies on the classpath.
 */
final class ProjectGenerator {

    static final int LAYERS = 5;
    private static final int CLASSES = 5;
    private static final int METHODS_PER_CLASS = 10;

    private static final String CODE_EDIT_MARKER = "// code-edit";

    private ProjectGenerator() {
    }

    /** What the benchmark needs to know about a generated project. */
    record Project(Path root, Map<String, List<String>> dependencies, String leaf, String core) {

        /** The changed target plus every target that depends on it, directly or through others. */
        Set<String> expectedRebuild(String changed) {
            Set<String> result = new TreeSet<>();
            Deque<String> queue = new ArrayDeque<>();
            result.add(changed);
            queue.add(changed);
            while (!queue.isEmpty()) {
                String current = queue.poll();
                for (Map.Entry<String, List<String>> entry : dependencies.entrySet()) {
                    if (entry.getValue().contains(current) && result.add(entry.getKey())) {
                        queue.add(entry.getKey());
                    }
                }
            }
            return result;
        }

        /** Every changed target plus everything downstream of any of them. */
        Set<String> expectedRebuild(Collection<String> changed) {
            Set<String> result = new TreeSet<>();
            for (String target : changed) {
                result.addAll(expectedRebuild(target));
            }
            return result;
        }

        /** The targets of one layer (0 is the bottom, the one everything else sits on), in generation order. */
        List<String> layer(int layer) {
            int width = dependencies.size() / LAYERS;
            return new ArrayList<>(dependencies.keySet()).subList(layer * width, (layer + 1) * width);
        }

        /** Every .java file in the project, sorted. */
        List<Path> sourceFiles() throws IOException {
            try (Stream<Path> files = Files.walk(root)) {
                return files.filter(f -> f.toString().endsWith(".java"))
                        .sorted()
                        .toList();
            }
        }
    }

    static Project generate(Path root, int targetCount) throws IOException {
        if (targetCount % LAYERS != 0 || targetCount / LAYERS < 2) {
            throw new IllegalArgumentException("Target count must be a multiple of " + LAYERS + " and at least "
                    + (2 * LAYERS) + ", got " + targetCount);
        }
        int width = targetCount / LAYERS;

        Map<String, List<String>> dependencies = new LinkedHashMap<>();
        for (int i = 0; i < targetCount; i++) {
            int layer = i / width;
            int position = i % width;
            List<String> deps = new ArrayList<>();
            if (layer > 0) {
                int below = (layer - 1) * width;
                deps.add(name(below + position));
                deps.add(name(below + (position + 1) % width));
                deps.sort(null);
            }
            dependencies.put(name(i), deps);
        }

        for (Map.Entry<String, List<String>> entry : dependencies.entrySet()) {
            writeTarget(root, entry.getKey(), entry.getValue());
        }
        Files.writeString(root.resolve("build.json"), buildJson(dependencies));
        return new Project(root, dependencies, name(targetCount - 1), name(0));
    }

    /** Changes the number returned on one marked line, so the change is real code. */
    static void editCode(Project project, String target, int n) throws IOException {
        Path file = classFile(project.root(), target, 0);
        String content = Files.readString(file);
        String edited = content.replaceAll("return \\d+; " + CODE_EDIT_MARKER, "return " + n + "; " + CODE_EDIT_MARKER);
        if (edited.equals(content)) {
            throw new IllegalStateException("Edit did not change " + file + "; was " + n + " used before?");
        }
        Files.writeString(file, edited);
    }

    /** Adds a comment line at the end of a file. The compiled classes do not change. */
    static void editComment(Project project, String target, int n) throws IOException {
        Path file = classFile(project.root(), target, 1);
        Files.writeString(file, Files.readString(file) + "// comment edit " + n + "\n");
    }

    private static String name(int i) {
        return String.format("t%03d", i);
    }

    private static Path classFile(Path root, String target, int index) {
        return root.resolve(target).resolve("src").resolve(target).resolve("C" + index + ".java");
    }

    private static void writeTarget(Path root, String target, List<String> deps) throws IOException {
        for (int c = 0; c < CLASSES; c++) {
            StringBuilder java = new StringBuilder();
            java.append("package ").append(target).append(";\n\n");
            java.append("public class C").append(c).append(" {\n\n");
            java.append("    public static int value() {\n");
            if (c == 0) {
                java.append("        return 0; ").append(CODE_EDIT_MARKER).append("\n");
            } else if (c < CLASSES - 1) {
                java.append("        return C").append(c - 1).append(".value() + ").append(c).append(";\n");
            } else {
                // The last class uses every dependency, so the declared edges are needed to compile.
                java.append("        int total = C").append(c - 1).append(".value();\n");
                for (String dep : deps) {
                    java.append("        total += ").append(dep).append(".C").append(CLASSES - 1).append(".value();\n");
                }
                java.append("        return total;\n");
            }
            java.append("    }\n");
            for (int m = 0; m < METHODS_PER_CLASS; m++) {
                java.append("\n    public int method").append(m).append("(int x) {\n");
                java.append("        return x * ").append(m + 1).append(" + value();\n");
                java.append("    }\n");
            }
            java.append("}\n");
            Path file = classFile(root, target, c);
            Files.createDirectories(file.getParent());
            Files.writeString(file, java.toString());
        }
    }

    private static String buildJson(Map<String, List<String>> dependencies) {
        List<String> lines = new ArrayList<>();
        for (Map.Entry<String, List<String>> entry : dependencies.entrySet()) {
            String target = entry.getKey();
            String deps = entry.getValue().stream().map(d -> "\"" + d + "\"").collect(Collectors.joining(", "));
            lines.add("    {\"name\": \"" + target + "\", \"sourceDirs\": [\"" + target + "/src\"], \"dependencies\": ["
                    + deps + "]}");
        }
        return "{\n  \"targets\": [\n" + String.join(",\n", lines) + "\n  ]\n}\n";
    }
}
