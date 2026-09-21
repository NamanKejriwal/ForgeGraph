package com.forgegraph.engine;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * A small project on disk for the engine and CLI tests: a {@code build.json} plus one source file per target,
 * {@code <target>/src/S.java}. Built for use with {@link FakeCompiler}, which does not read the Java.
 */
public final class TestProject {

    private final Path root;

    public TestProject(Path root) {
        this.root = root;
    }

    public Path root() {
        return root;
    }

    /** cli -> service -> model -> core. */
    public static TestProject chain(Path root) {
        return new TestProject(root).targets("core", "", "model", "core", "service", "model", "cli", "service");
    }

    /** top -> {left, right} -> base. */
    public static TestProject diamond(Path root) {
        return new TestProject(root).targets("base", "", "left", "base", "right", "base", "top", "left,right");
    }

    /** Three targets with no dependencies. */
    public static TestProject disconnected(Path root) {
        return new TestProject(root).targets("a", "", "b", "", "c", "");
    }

    /**
     * Writes {@code build.json} and a source file for each target. Arguments alternate a target name and its
     * comma-separated dependencies, e.g. {@code targets("core", "", "model", "core")}.
     */
    public TestProject targets(String... nameThenDependencies) {
        StringBuilder json = new StringBuilder("{\"targets\": [");
        for (int i = 0; i < nameThenDependencies.length; i += 2) {
            String name = nameThenDependencies[i];
            String dependencies = nameThenDependencies[i + 1];
            json.append(i == 0 ? "" : ", ")
                    .append("{\"name\": \"").append(name).append("\", \"sourceDirs\": [\"").append(name).append("/src\"]");
            if (!dependencies.isBlank()) {
                json.append(", \"dependencies\": [\"").append(dependencies.replace(",", "\", \"")).append("\"]");
            }
            json.append("}");
            edit(name, "class " + name + " {}");
        }
        json.append("]}");
        return config(json.toString());
    }

    /** Replaces {@code build.json} with the given text. */
    public TestProject config(String json) {
        write(root.resolve("build.json"), json);
        return this;
    }

    /** Creates or replaces the single source file of a target. */
    public TestProject edit(String target, String content) {
        write(sourceFile(target), content);
        return this;
    }

    public Path sourceFile(String target) {
        return root.resolve(target).resolve("src").resolve("S.java");
    }

    public Path cacheDir() {
        return root.resolve(".forgegraph");
    }

    private static void write(Path file, String content) {
        try {
            Files.createDirectories(file.getParent());
            Files.writeString(file, content);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
