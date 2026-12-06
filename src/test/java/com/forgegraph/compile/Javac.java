package com.forgegraph.compile;

import java.nio.file.Files;
import java.nio.file.Path;
import javax.tools.ToolProvider;

/** Test helpers for the tests that run the real Java compiler. */
public final class Javac {

    private Javac() {
    }

    /**
     * True if this JVM has a Java compiler, which is what ForgeGraph compiles with. Used with {@code @EnabledIf} so
     * tests skip visibly instead of failing.
     */
    public static boolean isAvailable() {
        return ToolProvider.getSystemJavaCompiler() != null;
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
