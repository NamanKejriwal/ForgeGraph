package com.forgegraph.fingerprint;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.forgegraph.scan.SourceFile;
import com.forgegraph.scan.SourceScanner;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class FingerprinterTest {

    private static final List<String> NO_FLAGS = List.of();
    private static final Map<String, String> NO_DEPS = Map.of();

    @TempDir
    Path root;

    /** Writes {@code base/relativePath} and returns the SourceFile a scanner rooted at {@code base} would report. */
    private static SourceFile file(Path base, String relativePath, String content) throws IOException {
        Path path = base.resolve(relativePath);
        Files.createDirectories(path.getParent());
        Files.writeString(path, content);
        return new SourceFile(relativePath, path);
    }

    private static String fingerprint(List<SourceFile> sources, List<String> flags, Map<String, String> deps) {
        return Fingerprinter.fingerprint(sources, flags, deps);
    }

    // ---- identical inputs ----

    @Test
    void identicalInputsGiveIdenticalFingerprint() throws IOException {
        List<SourceFile> sources = List.of(file(root, "src/A.java", "class A {}"), file(root, "src/B.java", "class B {}"));
        List<String> flags = List.of("-g", "-Xlint:all");
        Map<String, String> deps = Map.of("core", "aaa", "model", "bbb");

        String first = fingerprint(sources, flags, deps);
        String second = fingerprint(sources, flags, deps);

        assertEquals(first, second);
        assertTrue(first.matches("[0-9a-f]{64}"), "expected 64 lowercase hex characters but was " + first);
    }

    @Test
    void emptyInputsHaveAStableFingerprint() {
        assertEquals(fingerprint(List.of(), NO_FLAGS, NO_DEPS), fingerprint(List.of(), NO_FLAGS, NO_DEPS));
    }

    // ---- paths are part of the fingerprint ----

    @Test
    void sameContentAtDifferentPathsGivesDifferentFingerprints() throws IOException {
        SourceFile a = file(root, "src/A.java", "class X {}");
        SourceFile b = file(root, "src/B.java", "class X {}");

        assertNotEquals(fingerprint(List.of(a), NO_FLAGS, NO_DEPS), fingerprint(List.of(b), NO_FLAGS, NO_DEPS));
    }

    @Test
    void swappingContentsBetweenTwoPathsGivesADifferentFingerprint() throws IOException {
        Path one = root.resolve("one");
        Path two = root.resolve("two");
        List<SourceFile> original = List.of(file(one, "A.java", "x"), file(one, "B.java", "y"));
        List<SourceFile> swapped = List.of(file(two, "A.java", "y"), file(two, "B.java", "x"));

        assertNotEquals(fingerprint(original, NO_FLAGS, NO_DEPS), fingerprint(swapped, NO_FLAGS, NO_DEPS));
    }

    @Test
    void movingBytesFromOneFileToTheNextDoesNotCollide() throws IOException {
        // "ab" + "c" versus "a" + "bc": the same concatenated bytes, split differently.
        Path one = root.resolve("one");
        Path two = root.resolve("two");
        List<SourceFile> first = List.of(file(one, "A.java", "ab"), file(one, "B.java", "c"));
        List<SourceFile> second = List.of(file(two, "A.java", "a"), file(two, "B.java", "bc"));

        assertNotEquals(fingerprint(first, NO_FLAGS, NO_DEPS), fingerprint(second, NO_FLAGS, NO_DEPS));
    }

    @Test
    void movingBytesBetweenPathAndContentDoesNotCollide() throws IOException {
        // path "a" + content "bc" versus path "ab" + content "c".
        SourceFile first = file(root.resolve("one"), "a", "bc");
        SourceFile second = file(root.resolve("two"), "ab", "c");

        assertNotEquals(fingerprint(List.of(first), NO_FLAGS, NO_DEPS), fingerprint(List.of(second), NO_FLAGS, NO_DEPS));
    }

    // ---- ordering and location independence ----

    @Test
    void fileCreationOrderDoesNotMatter(@TempDir Path other) throws IOException {
        // Same project tree built in opposite orders, in two different directories. Equal fingerprints also
        // show that the absolute location is not part of the hash.
        for (String name : List.of("A", "B", "C")) {
            file(root, "src/" + name + ".java", "class " + name + " {}");
        }
        for (String name : List.of("C", "B", "A")) {
            file(other, "src/" + name + ".java", "class " + name + " {}");
        }

        String first = fingerprint(SourceScanner.scan(root, List.of("src")), NO_FLAGS, NO_DEPS);
        String second = fingerprint(SourceScanner.scan(other, List.of("src")), NO_FLAGS, NO_DEPS);

        assertEquals(first, second);
    }

    @Test
    void orderOfTheSourceListDoesNotMatter() throws IOException {
        List<SourceFile> sources = new ArrayList<>();
        for (int i = 0; i < 10; i++) {
            sources.add(file(root, "src/F" + i + ".java", "class F" + i + " {}"));
        }
        String expected = fingerprint(sources, NO_FLAGS, NO_DEPS);

        Collections.reverse(sources);
        assertEquals(expected, fingerprint(sources, NO_FLAGS, NO_DEPS));

        Collections.shuffle(sources, new Random(1));
        assertEquals(expected, fingerprint(sources, NO_FLAGS, NO_DEPS));
    }

    // ---- content ----

    @Test
    void sourceContentChangeGivesADifferentFingerprint() throws IOException {
        SourceFile source = file(root, "src/A.java", "class A {}");
        String before = fingerprint(List.of(source), NO_FLAGS, NO_DEPS);

        Files.writeString(source.absolutePath(), "class A { }");
        String after = fingerprint(List.of(source), NO_FLAGS, NO_DEPS);

        assertNotEquals(before, after);
    }

    @Test
    void restoringTheOriginalContentRestoresTheFingerprint() throws IOException {
        SourceFile source = file(root, "src/A.java", "class A {}");
        String before = fingerprint(List.of(source), NO_FLAGS, NO_DEPS);

        Files.writeString(source.absolutePath(), "changed");
        Files.writeString(source.absolutePath(), "class A {}");

        assertEquals(before, fingerprint(List.of(source), NO_FLAGS, NO_DEPS));
    }

    @Test
    void lineEndingsAreHashedAsIs() throws IOException {
        SourceFile unix = file(root.resolve("one"), "A.java", "a\nb\n");
        SourceFile windows = file(root.resolve("two"), "A.java", "a\r\nb\r\n");

        assertNotEquals(fingerprint(List.of(unix), NO_FLAGS, NO_DEPS), fingerprint(List.of(windows), NO_FLAGS, NO_DEPS));
    }

    @Test
    void addingOrRemovingASourceFileChangesTheFingerprint() throws IOException {
        SourceFile a = file(root, "src/A.java", "class A {}");
        SourceFile b = file(root, "src/B.java", "class B {}");

        String one = fingerprint(List.of(a), NO_FLAGS, NO_DEPS);
        String two = fingerprint(List.of(a, b), NO_FLAGS, NO_DEPS);

        assertNotEquals(one, two);
        assertNotEquals(one, fingerprint(List.of(), NO_FLAGS, NO_DEPS));
    }

    // ---- compiler flags ----

    @Test
    void compilerFlagChangeGivesADifferentFingerprint() throws IOException {
        List<SourceFile> sources = List.of(file(root, "src/A.java", "class A {}"));

        String none = fingerprint(sources, NO_FLAGS, NO_DEPS);
        String one = fingerprint(sources, List.of("-g"), NO_DEPS);
        String other = fingerprint(sources, List.of("-O"), NO_DEPS);
        String two = fingerprint(sources, List.of("-g", "-O"), NO_DEPS);

        assertEquals(4, Set.of(none, one, other, two).size(), "all four flag sets must fingerprint differently");
    }

    @Test
    void compilerFlagOrderingDoesAffectTheResult() throws IOException {
        List<SourceFile> sources = List.of(file(root, "src/A.java", "class A {}"));

        assertNotEquals(
                fingerprint(sources, List.of("-g", "-Xlint"), NO_DEPS),
                fingerprint(sources, List.of("-Xlint", "-g"), NO_DEPS));
    }

    @Test
    void flagBoundariesAreUnambiguous() {
        assertNotEquals(fingerprint(List.of(), List.of("ab"), NO_DEPS), fingerprint(List.of(), List.of("a", "b"), NO_DEPS));
    }

    // ---- dependency fingerprints ----

    @Test
    void dependencyFingerprintChangeGivesADifferentFingerprint() throws IOException {
        List<SourceFile> sources = List.of(file(root, "src/A.java", "class A {}"));

        String before = fingerprint(sources, NO_FLAGS, Map.of("core", "aaa"));

        assertNotEquals(before, fingerprint(sources, NO_FLAGS, Map.of("core", "aab")));
        assertNotEquals(before, fingerprint(sources, NO_FLAGS, Map.of("core", "aaa", "model", "bbb")));
        assertNotEquals(before, fingerprint(sources, NO_FLAGS, NO_DEPS));
        assertNotEquals(before, fingerprint(sources, NO_FLAGS, Map.of("renamed", "aaa")));
    }

    @Test
    void swappingWhichDependencyHasWhichFingerprintChangesTheResult() {
        assertNotEquals(
                fingerprint(List.of(), NO_FLAGS, Map.of("core", "aaa", "model", "bbb")),
                fingerprint(List.of(), NO_FLAGS, Map.of("core", "bbb", "model", "aaa")));
    }

    @Test
    void dependencyOrderingDoesNotAffectTheResult() throws IOException {
        List<SourceFile> sources = List.of(file(root, "src/A.java", "class A {}"));
        Map<String, String> forward = new LinkedHashMap<>();
        forward.put("core", "aaa");
        forward.put("model", "bbb");
        forward.put("util", "ccc");
        Map<String, String> backward = new LinkedHashMap<>();
        backward.put("util", "ccc");
        backward.put("model", "bbb");
        backward.put("core", "aaa");

        assertEquals(fingerprint(sources, NO_FLAGS, forward), fingerprint(sources, NO_FLAGS, backward));
    }

    // ---- the documented layout ----

    @Test
    void matchesTheDocumentedByteLayout() throws Exception {
        SourceFile b = file(root, "src/B.java", "class B {}");
        SourceFile a = file(root, "src/A.java", "class A {}");

        // Independent re-implementation of the layout in Fingerprinter's Javadoc.
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        DataOutputStream out = new DataOutputStream(bytes);
        writeString(out, "forgegraph-fingerprint-v1");
        out.writeInt(2);
        writeString(out, "src/A.java");
        writeBytes(out, "class A {}".getBytes(StandardCharsets.UTF_8));
        writeString(out, "src/B.java");
        writeBytes(out, "class B {}".getBytes(StandardCharsets.UTF_8));
        out.writeInt(2);
        writeString(out, "-g");
        writeString(out, "-Xlint");
        out.writeInt(2);
        writeString(out, "core");
        writeString(out, "fp-core");
        writeString(out, "model");
        writeString(out, "fp-model");
        String expected = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes.toByteArray()));

        // Arguments deliberately given in unsorted order.
        String actual = fingerprint(
                List.of(b, a), List.of("-g", "-Xlint"), Map.of("model", "fp-model", "core", "fp-core"));

        assertEquals(expected, actual);
    }

    private static void writeString(DataOutputStream out, String value) throws IOException {
        writeBytes(out, value.getBytes(StandardCharsets.UTF_8));
    }

    private static void writeBytes(DataOutputStream out, byte[] value) throws IOException {
        out.writeInt(value.length);
        out.write(value);
    }

    // ---- errors ----

    @Test
    void unreadableSourceFileIsAnUncheckedIOException() {
        SourceFile missing = new SourceFile("src/Gone.java", root.resolve("src/Gone.java"));

        assertThrows(UncheckedIOException.class, () -> fingerprint(List.of(missing), NO_FLAGS, NO_DEPS));
    }

    @Test
    void duplicateRelativePathsAreRejected() throws IOException {
        SourceFile first = file(root.resolve("one"), "A.java", "x");
        SourceFile second = file(root.resolve("two"), "A.java", "y");

        IllegalArgumentException e = assertThrows(
                IllegalArgumentException.class, () -> fingerprint(List.of(first, second), NO_FLAGS, NO_DEPS));

        assertTrue(e.getMessage().contains("A.java"), e.getMessage());
    }
}
