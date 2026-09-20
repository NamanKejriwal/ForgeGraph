package com.forgegraph.compile;

import java.nio.file.Files;
import java.nio.file.Path;

/** Test helpers for the tests that run the real {@code javac}. */
public final class Javac {

    private static Boolean available;

    private Javac() {
    }

    /** True if a working {@code javac} is on the PATH. Used with {@code @EnabledIf} so tests skip visibly instead of failing. */
    public static synchronized boolean isAvailable() {
        if (available == null) {
            try {
                Process process = new ProcessBuilder("javac", "-version").redirectErrorStream(true).start();
                process.getInputStream().readAllBytes();
                available = process.waitFor() == 0;
            } catch (Exception e) {
                available = false;
            }
        }
        return available;
    }

    /** Writes a file, creating parent directories, and returns its path. */
    public static Path write(Path file, String content) throws java.io.IOException {
        Files.createDirectories(file.getParent());
        return Files.writeString(file, content);
    }

    /** The class file version (major) recorded in the first bytes of a {@code .class} file. */
    public static int majorVersion(Path classFile) throws java.io.IOException {
        byte[] bytes = Files.readAllBytes(classFile);
        return ((bytes[6] & 0xff) << 8) | (bytes[7] & 0xff);
    }
}
