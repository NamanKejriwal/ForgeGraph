package com.forgegraph.compile;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Request validation, result semantics, and the failure modes that need no real compiler. */
class CompileModelTest {

    @TempDir
    Path root;

    private Path abs(String name) {
        return root.resolve(name);
    }

    // ---- CompileRequest: malformed input ----

    @Test
    void aValidRequestIsAccepted() {
        CompileRequest request = new CompileRequest(
                List.of(abs("A.java")), List.of(abs("dep")), abs("out"), List.of("-g", "-Xlint:all"));

        assertEquals(List.of(abs("A.java")), request.sources());
        assertEquals(List.of("-g", "-Xlint:all"), request.compilerFlags());
    }

    @Test
    void noSourceFilesIsRejected() {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> new CompileRequest(List.of(), List.of(), abs("out"), List.of()));

        assertTrue(e.getMessage().contains("no source files"), e.getMessage());
    }

    @Test
    void relativePathsAreRejectedSoTheWorkingDirectoryNeverMatters() {
        assertThrows(IllegalArgumentException.class,
                () -> new CompileRequest(List.of(Path.of("src/A.java")), List.of(), abs("out"), List.of()));
        assertThrows(IllegalArgumentException.class,
                () -> new CompileRequest(List.of(abs("A.java")), List.of(Path.of("dep")), abs("out"), List.of()));
        assertThrows(IllegalArgumentException.class,
                () -> new CompileRequest(List.of(abs("A.java")), List.of(), Path.of("out"), List.of()));
    }

    @Test
    void blankFlagsAndNullsAreRejected() {
        assertThrows(IllegalArgumentException.class,
                () -> new CompileRequest(List.of(abs("A.java")), List.of(), abs("out"), List.of("-g", " ")));
        assertThrows(IllegalArgumentException.class,
                () -> new CompileRequest(List.of(abs("A.java")), List.of(), null, List.of()));
        assertThrows(NullPointerException.class,
                () -> new CompileRequest(null, List.of(), abs("out"), List.of()));
        List<Path> withNull = new ArrayList<>();
        withNull.add(null);
        assertThrows(NullPointerException.class,
                () -> new CompileRequest(withNull, List.of(), abs("out"), List.of()));
    }

    @Test
    void requestListsAreCopiedAndImmutable() {
        List<Path> sources = new ArrayList<>(List.of(abs("A.java")));
        CompileRequest request = new CompileRequest(sources, List.of(), abs("out"), List.of());

        sources.add(abs("B.java"));

        assertEquals(1, request.sources().size());
        assertThrows(UnsupportedOperationException.class, () -> request.sources().add(abs("C.java")));
    }

    // ---- CompileResult ----

    @Test
    void resultDistinguishesSuccessCompileErrorsAndNotRun() {
        assertTrue(new CompileResult(0, "", List.of()).succeeded());

        CompileResult errors = new CompileResult(1, "1 error", List.of("javac"));
        assertFalse(errors.succeeded());
        assertTrue(errors.compilerRan());

        CompileResult notRun = new CompileResult(CompileResult.NOT_RUN, "no javac", List.of());
        assertFalse(notRun.succeeded());
        assertFalse(notRun.compilerRan());
    }

    // ---- a compiler that cannot be started ----

    @Test
    void missingCompilerExecutableIsAFailedResultNotAnException() throws Exception {
        Path source = Javac.write(abs("src/A.java"), "class A {}");
        Path out = abs("out");
        JavacCompiler compiler = new JavacCompiler("definitely-not-a-real-javac-executable");

        CompileResult result = compiler.compile(new CompileRequest(List.of(source), List.of(), out, List.of()));

        assertFalse(result.succeeded());
        assertFalse(result.compilerRan());
        assertEquals(CompileResult.NOT_RUN, result.exitCode());
        assertTrue(result.output().contains("definitely-not-a-real-javac-executable"), result.output());
        assertFalse(Files.exists(out.resolve("A.class")));
    }

    @Test
    void theArgumentFileIsDeletedEvenWhenTheCompilerCannotBeStarted() throws Exception {
        Path source = Javac.write(abs("src/A.java"), "class A {}");

        CompileResult result = new JavacCompiler("definitely-not-a-real-javac-executable")
                .compile(new CompileRequest(List.of(source), List.of(), abs("out"), List.of()));

        String argumentFile = result.command().get(result.command().size() - 1);
        assertTrue(argumentFile.startsWith("@"), argumentFile);
        assertFalse(Files.exists(Path.of(argumentFile.substring(1))), "temporary argument file must be cleaned up");
    }
}
