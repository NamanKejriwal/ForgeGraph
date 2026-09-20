package com.forgegraph.scan;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class SourceScannerTest {

    @TempDir
    Path root;

    private void write(String relativePath, String content) throws IOException {
        Path file = root.resolve(relativePath);
        Files.createDirectories(file.getParent());
        Files.writeString(file, content);
    }

    private static List<String> relativePaths(List<SourceFile> files) {
        return files.stream().map(SourceFile::relativePath).toList();
    }

    // ---- discovery ----

    @Test
    void findsFilesInNestedSourceDirectories() throws IOException {
        write("src/C.java", "class C {}");
        write("src/com/acme/A.java", "class A {}");
        write("src/com/acme/util/B.java", "class B {}");

        List<SourceFile> files = SourceScanner.scan(root, List.of("src"));

        assertEquals(List.of("src/C.java", "src/com/acme/A.java", "src/com/acme/util/B.java"), relativePaths(files));
    }

    @Test
    void findsMultipleFilesInOneDirectory() throws IOException {
        write("src/A.java", "");
        write("src/B.java", "");
        write("src/C.java", "");

        assertEquals(List.of("src/A.java", "src/B.java", "src/C.java"),
                relativePaths(SourceScanner.scan(root, List.of("src"))));
    }

    @Test
    void absolutePathPointsAtTheRealFile() throws IOException {
        write("src/com/A.java", "class A {}");

        SourceFile file = SourceScanner.scan(root, List.of("src")).get(0);

        assertEquals(root.resolve("src/com/A.java"), file.absolutePath());
        assertTrue(Files.isRegularFile(file.absolutePath()));
    }

    @Test
    void combinesSeveralSourceDirectories() throws IOException {
        write("b/B.java", "");
        write("a/A.java", "");

        assertEquals(List.of("a/A.java", "b/B.java"), relativePaths(SourceScanner.scan(root, List.of("b", "a"))));
    }

    @Test
    void overlappingSourceDirectoriesDoNotProduceDuplicates() throws IOException {
        write("src/A.java", "");
        write("src/inner/B.java", "");

        List<SourceFile> files = SourceScanner.scan(root, List.of("src", "src/inner", "src"));

        assertEquals(List.of("src/A.java", "src/inner/B.java"), relativePaths(files));
    }

    @Test
    void emptyDirectoryOrNoDirectoriesGiveAnEmptyList() throws IOException {
        Files.createDirectories(root.resolve("empty"));

        assertEquals(List.of(), SourceScanner.scan(root, List.of("empty")));
        assertEquals(List.of(), SourceScanner.scan(root, List.of()));
    }

    // ---- ordering and determinism ----

    @Test
    void resultIsSortedByRelativePathWhateverTheCreationOrder() throws IOException {
        write("z/Z.java", "");
        write("m/M.java", "");
        write("a/A.java", "");
        write("a/B.java", "");

        List<String> paths = relativePaths(SourceScanner.scan(root, List.of("z", "m", "a")));

        assertEquals(List.of("a/A.java", "a/B.java", "m/M.java", "z/Z.java"), paths);
    }

    @Test
    void orderingIsPlainStringOrderSoUppercaseSortsBeforeLowercase() throws IOException {
        write("src/a.java", "");
        write("src/B.java", "");

        assertEquals(List.of("src/B.java", "src/a.java"), relativePaths(SourceScanner.scan(root, List.of("src"))));
    }

    @Test
    void repeatedScansGiveIdenticalResults() throws IOException {
        write("src/A.java", "");
        write("src/x/B.java", "");

        assertEquals(SourceScanner.scan(root, List.of("src")), SourceScanner.scan(root, List.of("src")));
    }

    @Test
    void resultIsImmutable() throws IOException {
        write("src/A.java", "");

        List<SourceFile> files = SourceScanner.scan(root, List.of("src"));

        assertThrows(UnsupportedOperationException.class, () -> files.add(files.get(0)));
    }

    // ---- path normalization ----

    @Test
    void relativePathsUseForwardSlashesRelativeToTheProjectRoot() throws IOException {
        write("core/src/com/acme/A.java", "");

        String path = SourceScanner.scan(root, List.of("core/src")).get(0).relativePath();

        assertEquals("core/src/com/acme/A.java", path);
        assertFalse(path.contains("\\"));
        assertFalse(path.startsWith("/"));
    }

    @Test
    void differentSpellingsOfTheSameDirectoryGiveTheSamePaths() throws IOException {
        write("src/A.java", "");
        List<String> expected = List.of("src/A.java");

        assertEquals(expected, relativePaths(SourceScanner.scan(root, List.of("src"))));
        assertEquals(expected, relativePaths(SourceScanner.scan(root, List.of("./src"))));
        assertEquals(expected, relativePaths(SourceScanner.scan(root, List.of("src/"))));
        assertEquals(expected, relativePaths(SourceScanner.scan(root, List.of("other/../src"))));
    }

    // ---- what counts as a source file ----

    @Test
    void nonJavaFilesAreIgnored() throws IOException {
        write("src/A.java", "class A {}");
        write("src/README.md", "docs");
        write("src/notes.txt", "notes");
        write("src/A.java.bak", "backup");
        write("src/B.class", "bytecode");
        write("src/Upper.JAVA", "wrong case");
        write("src/pkg/data.json", "{}");
        Files.createDirectories(root.resolve("src/fake.java")); // a directory whose name ends in .java

        assertEquals(List.of("src/A.java"), relativePaths(SourceScanner.scan(root, List.of("src"))));
    }

    @Test
    void contentIsNeverInspected() throws IOException {
        // Not valid Java, and mentions imports of nonexistent packages: still just a file named *.java.
        write("src/Broken.java", "import does.not.Exist; this is not java at all");

        assertEquals(List.of("src/Broken.java"), relativePaths(SourceScanner.scan(root, List.of("src"))));
    }

    // ---- invalid source directories ----

    @Test
    void missingSourceDirectoryIsAScanException() {
        ScanException e = assertThrows(ScanException.class, () -> SourceScanner.scan(root, List.of("nope/src")));

        assertTrue(e.getMessage().contains("nope/src"), e.getMessage());
        assertTrue(e.getMessage().contains("does not exist"), e.getMessage());
    }

    @Test
    void allInvalidDirectoriesAreReportedTogether() throws IOException {
        write("src/A.java", "");
        write("afile.txt", "not a directory");

        ScanException e = assertThrows(
                ScanException.class, () -> SourceScanner.scan(root, List.of("src", "missing1", "afile.txt", "missing2")));

        assertTrue(e.getMessage().contains("missing1 (does not exist)"), e.getMessage());
        assertTrue(e.getMessage().contains("missing2 (does not exist)"), e.getMessage());
        assertTrue(e.getMessage().contains("afile.txt (not a directory)"), e.getMessage());
        assertFalse(e.getMessage().contains("src ("), "the valid directory must not be reported: " + e.getMessage());
    }

    @Test
    void sourceDirectoryOutsideTheProjectRootIsRejectedEvenIfItExists() throws IOException {
        Path project = root.resolve("project");
        Files.createDirectories(project);
        write("other/X.java", "");

        ScanException e = assertThrows(ScanException.class, () -> SourceScanner.scan(project, List.of("../other")));

        assertTrue(e.getMessage().contains("outside the project root"), e.getMessage());
    }
}
