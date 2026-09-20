package com.forgegraph.fingerprint;

import com.forgegraph.scan.SourceFile;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * Computes a target's SHA-256 fingerprint:
 *
 * <pre>
 * fingerprint = sorted source paths and contents + compiler flags + direct dependency fingerprints
 * </pre>
 *
 * <p>Because a target's fingerprint includes the fingerprints of its direct dependencies, a change
 * anywhere upstream changes every downstream fingerprint.
 *
 * <p>The digest input is, in order (all integers are 4-byte big-endian):
 *
 * <pre>
 * string  FORMAT_TAG
 * int     number of source files
 *   per file, sorted by relative path:  string relativePath, bytes content
 * int     number of compiler flags
 *   per flag, in the given order:       string flag
 * int     number of dependencies
 *   per dependency, sorted by name:     string targetName, string dependencyFingerprint
 *
 * string = int UTF-8 byte length, then those bytes
 * bytes  = int length, then those bytes
 * </pre>
 *
 * <p>Every variable-length field is length-prefixed and every group is count-prefixed, so two different
 * inputs can never produce the same byte stream by shifting a boundary (for example
 * {@code "ab" + "c"} versus {@code "a" + "bc"}). Only the project-relative path is hashed, never the
 * absolute location, so a project fingerprints the same wherever it is checked out. File bytes are hashed
 * as-is, with no line-ending normalization. Nothing about the JDK or environment is included.
 */
public final class Fingerprinter {

    /** Names the layout above; bump it if the layout ever changes so old fingerprints stop matching. */
    private static final String FORMAT_TAG = "forgegraph-fingerprint-v1";

    private Fingerprinter() {
    }

    /**
     * @param sources                the target's source files, in any order
     * @param compilerFlags          compiler flags; their order is significant
     * @param dependencyFingerprints fingerprint of each direct dependency, keyed by target name; order is not significant
     * @return the fingerprint as 64 lowercase hex characters
     * @throws IllegalArgumentException if two source files share a relative path
     * @throws UncheckedIOException     if a source file cannot be read
     */
    public static String fingerprint(
            List<SourceFile> sources, List<String> compilerFlags, Map<String, String> dependencyFingerprints) {
        List<SourceFile> sortedSources = sortedByRelativePath(sources);
        Map<String, String> sortedDependencies = new TreeMap<>(dependencyFingerprints);

        MessageDigest digest = newSha256();
        putString(digest, FORMAT_TAG);

        putInt(digest, sortedSources.size());
        for (SourceFile source : sortedSources) {
            putString(digest, source.relativePath());
            putBytes(digest, readContent(source));
        }

        putInt(digest, compilerFlags.size());
        for (String flag : compilerFlags) {
            putString(digest, flag);
        }

        putInt(digest, sortedDependencies.size());
        sortedDependencies.forEach((name, fingerprint) -> {
            putString(digest, name);
            putString(digest, fingerprint);
        });

        return HexFormat.of().formatHex(digest.digest());
    }

    private static List<SourceFile> sortedByRelativePath(List<SourceFile> sources) {
        List<SourceFile> sorted = sources.stream()
                .sorted(Comparator.comparing(SourceFile::relativePath))
                .toList();
        for (int i = 1; i < sorted.size(); i++) {
            if (sorted.get(i).relativePath().equals(sorted.get(i - 1).relativePath())) {
                throw new IllegalArgumentException("Duplicate source file path: " + sorted.get(i).relativePath());
            }
        }
        return sorted;
    }

    private static byte[] readContent(SourceFile source) {
        try {
            return Files.readAllBytes(source.absolutePath());
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot read source file " + source.absolutePath(), e);
        }
    }

    private static MessageDigest newSha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            // Every Java platform is required to provide SHA-256.
            throw new IllegalStateException("SHA-256 is not available", e);
        }
    }

    private static void putInt(MessageDigest digest, int value) {
        digest.update(ByteBuffer.allocate(Integer.BYTES).putInt(value).array());
    }

    private static void putBytes(MessageDigest digest, byte[] bytes) {
        putInt(digest, bytes.length);
        digest.update(bytes);
    }

    private static void putString(MessageDigest digest, String value) {
        putBytes(digest, value.getBytes(StandardCharsets.UTF_8));
    }
}
