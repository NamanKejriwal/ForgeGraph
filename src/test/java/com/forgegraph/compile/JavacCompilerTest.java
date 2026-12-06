package com.forgegraph.compile;

import static com.forgegraph.compile.Javac.majorVersion;
import static com.forgegraph.compile.Javac.write;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeFalse;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.api.io.TempDir;

/** Runs the real {@code javac}. Skipped, visibly, if there is none on the PATH. */
@EnabledIf("com.forgegraph.compile.Javac#isAvailable")
class JavacCompilerTest {

    private static final String HELLO = "package hello; public class Hello { public static String hi() { return \"hi\"; } }";

    @TempDir
    Path root;

    private final JavacCompiler compiler = new JavacCompiler();

    private CompileResult compile(List<Path> sources, List<Path> classpath, Path out, List<String> flags) {
        return compiler.compile(new CompileRequest(sources, classpath, out, flags));
    }

    private CompileResult compile(Path source, Path out) {
        return compile(List.of(source), List.of(), out, List.of());
    }

    // ---- success ----

    @Test
    void compilesASourceFileIntoTheOutputDirectory() throws IOException {
        Path source = write(root.resolve("src/hello/Hello.java"), HELLO);
        Path out = root.resolve("out");

        CompileResult result = compile(source, out);

        assertTrue(result.succeeded(), result.output());
        assertEquals(0, result.exitCode());
        assertTrue(Files.isRegularFile(out.resolve("hello/Hello.class")));
    }

    @Test
    void compilesSeveralFilesInNestedPackagesInOneRun() throws IOException {
        Path a = write(root.resolve("src/a/A.java"), "package a; public class A { public b.c.C c() { return new b.c.C(); } }");
        Path c = write(root.resolve("src/b/c/C.java"), "package b.c; public class C {}");
        Path out = root.resolve("out");

        CompileResult result = compile(List.of(a, c), List.of(), out, List.of());

        assertTrue(result.succeeded(), result.output());
        assertTrue(Files.isRegularFile(out.resolve("a/A.class")));
        assertTrue(Files.isRegularFile(out.resolve("b/c/C.class")));
    }

    @Test
    void warningsOnASuccessfulCompileAreKeptInTheOutput() throws IOException {
        Path source = write(root.resolve("src/Raw.java"), "class Raw { java.util.List l = new java.util.ArrayList(); }");

        CompileResult result = compile(List.of(source), List.of(), root.resolve("out"), List.of("-Xlint:rawtypes"));

        assertTrue(result.succeeded(), result.output());
        assertTrue(result.output().contains("warning"), result.output());
    }

    // ---- compiler flags ----

    @Test
    void configuredFlagsReachTheCompiler() throws IOException {
        Path source = write(root.resolve("src/hello/Hello.java"), HELLO);
        Path release11 = root.resolve("out11");
        Path defaultRelease = root.resolve("outDefault");

        assertTrue(compile(List.of(source), List.of(), release11, List.of("--release", "11")).succeeded());
        assertTrue(compile(source, defaultRelease).succeeded());

        assertEquals(55, majorVersion(release11.resolve("hello/Hello.class")), "Java 11 class files are version 55");
        assertNotEquals(55, majorVersion(defaultRelease.resolve("hello/Hello.class")));
    }

    @Test
    void aFlagCanTurnAWarningIntoAFailure() throws IOException {
        Path source = write(root.resolve("src/Raw.java"), "class Raw { java.util.List l = new java.util.ArrayList(); }");

        CompileResult strict = compile(List.of(source), List.of(), root.resolve("out1"), List.of("-Xlint:rawtypes", "-Werror"));
        CompileResult lenient = compile(source, root.resolve("out2"));

        assertFalse(strict.succeeded());
        assertTrue(strict.output().contains("warnings found and -Werror specified"), strict.output());
        assertTrue(lenient.succeeded(), lenient.output());
    }

    @Test
    void aDashDFlagCannotRedirectTheOutputAwayFromTheOutputDirectory() throws IOException {
        Path source = write(root.resolve("src/hello/Hello.java"), HELLO);
        Path out = root.resolve("out");
        Path elsewhere = root.resolve("elsewhere");

        CompileResult result = compile(List.of(source), List.of(), out, List.of("-d", elsewhere.toString()));

        assertTrue(result.succeeded(), result.output());
        assertTrue(Files.isRegularFile(out.resolve("hello/Hello.class")));
        assertFalse(Files.exists(elsewhere), "ForgeGraph's own -d comes last and wins");
    }

    // ---- classpath ----

    @Test
    void dependencyClassesOnTheClasspathAreVisibleToTheSources() throws IOException {
        Path depOut = root.resolve("depOut");
        assertTrue(compile(write(root.resolve("dep/Dep.java"), "public class Dep { public static int v() { return 1; } }"), depOut).succeeded());
        Path user = write(root.resolve("src/User.java"), "class User { int x = Dep.v(); }");

        CompileResult withClasspath = compile(List.of(user), List.of(depOut), root.resolve("out1"), List.of());
        CompileResult withoutClasspath = compile(List.of(user), List.of(), root.resolve("out2"), List.of());

        assertTrue(withClasspath.succeeded(), withClasspath.output());
        assertFalse(withoutClasspath.succeeded());
        assertTrue(withoutClasspath.output().contains("cannot find symbol"), withoutClasspath.output());
    }

    @Test
    void severalClasspathEntriesAreAllUsed() throws IOException {
        Path out1 = root.resolve("dep1Out");
        Path out2 = root.resolve("dep2Out");
        assertTrue(compile(write(root.resolve("dep1/D1.java"), "public class D1 {}"), out1).succeeded());
        assertTrue(compile(write(root.resolve("dep2/D2.java"), "public class D2 {}"), out2).succeeded());
        Path user = write(root.resolve("src/User.java"), "class User { D1 a; D2 b; }");

        CompileResult result = compile(List.of(user), List.of(out1, out2), root.resolve("out"), List.of());

        assertTrue(result.succeeded(), result.output());
        int cp = result.command().indexOf("-cp");
        assertEquals(out1 + File.pathSeparator + out2, result.command().get(cp + 1));
    }

    @Test
    void aClasspathInTheFlagsCannotReplaceTheDependencyClasspath() throws IOException {
        Path depOut = root.resolve("depOut");
        assertTrue(compile(write(root.resolve("dep/Dep.java"), "public class Dep {}"), depOut).succeeded());
        Path user = write(root.resolve("src/User.java"), "class User { Dep d; }");

        CompileResult result = compile(List.of(user), List.of(depOut), root.resolve("out"),
                List.of("-cp", root.resolve("nowhere").toString()));

        assertTrue(result.succeeded(), "ForgeGraph's own -cp comes last and wins: " + result.output());
    }

    @Test
    void aClasspathIsAlwaysPassedSoTheWorkingDirectoryAndCLASSPATHNeverLeakIn() throws IOException {
        Path source = write(root.resolve("src/hello/Hello.java"), HELLO);
        Path out = root.resolve("out");

        CompileResult result = compile(source, out); // a target with no dependencies

        int cp = result.command().indexOf("-cp");
        assertTrue(cp >= 0, "javac would otherwise search the current directory: " + result.command());
        assertEquals(out.toString(), result.command().get(cp + 1), "an empty classpath falls back to the empty output directory");
    }

    // ---- failure ----

    @Test
    void aCompileErrorIsAFailedResultWithJavacsOwnDiagnostics() throws IOException {
        Path source = write(root.resolve("src/Bad.java"), "class Bad {\n    int x = \"not an int\";\n}\n");
        Path out = root.resolve("out");

        CompileResult result = compile(source, out);

        assertFalse(result.succeeded());
        assertTrue(result.compilerRan());
        assertEquals(1, result.exitCode());
        assertTrue(result.output().contains("Bad.java:2: error:"), "file and line number: " + result.output());
        assertTrue(result.output().contains("incompatible types"), result.output());
        assertTrue(result.output().contains("1 error"), result.output());
        assertFalse(Files.exists(out.resolve("Bad.class")));
    }

    @Test
    void anAnnotationProcessorThatCrashesIsAFailedResultWithTheCrashInTheOutput() throws IOException {
        // The javac command exits with 4 and prints the stack trace when a processor throws; the in-process
        // compiler must report the same thing as a result, not let the exception escape.
        Path processorDir = root.resolve("processor");
        Path processorSource = write(processorDir.resolve("Crash.java"), """
                import java.util.Set;
                import javax.annotation.processing.*;
                import javax.lang.model.element.TypeElement;

                @SupportedAnnotationTypes("*")
                public class Crash extends AbstractProcessor {
                    @Override
                    public boolean process(Set<? extends TypeElement> annotations, RoundEnvironment round) {
                        throw new IllegalStateException("processor exploded");
                    }
                }
                """);
        assertTrue(compile(List.of(processorSource), List.of(), processorDir, List.of()).succeeded());
        Path source = write(root.resolve("src/hello/Hello.java"), HELLO);

        CompileResult result = compile(List.of(source), List.of(), root.resolve("out"),
                List.of("-processorpath", processorDir.toString(), "-processor", "Crash"));

        assertFalse(result.succeeded());
        assertTrue(result.compilerRan());
        assertEquals(4, result.exitCode(), "javac's exit code for an abnormal stop");
        assertTrue(result.output().contains("processor exploded"), result.output());
    }

    @Test
    void everyErrorIsReported() throws IOException {
        Path a = write(root.resolve("src/A.java"), "class A { int x = \"a\"; }");
        Path b = write(root.resolve("src/B.java"), "class B { int y = \"b\"; }");

        CompileResult result = compile(List.of(a, b), List.of(), root.resolve("out"), List.of());

        assertTrue(result.output().contains("2 errors"), result.output());
        assertTrue(result.output().contains("A.java") && result.output().contains("B.java"), result.output());
    }

    @Test
    void aMissingSourceFileIsAFailedResult() {
        CompileResult result = compile(root.resolve("src/DoesNotExist.java"), root.resolve("out"));

        assertFalse(result.succeeded());
        assertTrue(result.compilerRan());
        assertTrue(result.output().contains("DoesNotExist.java"), result.output());
    }

    @Test
    void aFailedResultRecordsTheCommandThatWasRun() throws IOException {
        Path source = write(root.resolve("src/Bad.java"), "class Bad { int x = \"s\"; }");
        Path out = root.resolve("out");

        CompileResult result = compile(List.of(source), List.of(), out, List.of("-g"));

        List<String> command = result.command();
        assertEquals("javac", command.get(0));
        assertEquals("-g", command.get(1));
        assertEquals("-d", command.get(2));
        assertEquals(out.toString(), command.get(3));
        assertEquals("-cp", command.get(4));
        assertEquals(source.toString(), command.get(command.size() - 1), "the sources come last");
    }

    // ---- source paths ----

    @Test
    void sourcePathsWithSpacesAreHandled() throws IOException {
        Path source = write(root.resolve("my project/src dir/hello/Hello.java"), HELLO);
        Path out = root.resolve("out dir");

        CompileResult result = compile(source, out);

        assertTrue(result.succeeded(), result.output());
        assertTrue(Files.isRegularFile(out.resolve("hello/Hello.class")));
    }

    @Test
    void sourcePathsWithQuotesAreHandled() throws IOException {
        assumeFalse(System.getProperty("os.name").toLowerCase().contains("win"), "quotes are not valid in Windows file names");
        Path source = write(root.resolve("we\"ird/hello/Hello.java"), HELLO);

        CompileResult result = compile(source, root.resolve("out"));

        assertTrue(result.succeeded(), result.output());
    }

    @Test
    void manySourceFilesCompileInOneRun() throws IOException {
        List<Path> sources = new ArrayList<>();
        for (int i = 0; i < 300; i++) {
            sources.add(write(root.resolve("src/pkg/C" + i + ".java"), "package pkg; class C" + i + " {}"));
        }
        Path out = root.resolve("out");

        CompileResult result = compile(sources, List.of(), out, List.of());

        assertTrue(result.succeeded(), result.output());
        assertTrue(Files.isRegularFile(out.resolve("pkg/C299.class")));
    }

    // ---- determinism ----

    @Test
    void compilingTheSameSourcesTwiceGivesIdenticalClassFilesAndOutput() throws IOException {
        Path a = write(root.resolve("src/a/A.java"), "package a; public class A { public int f() { return 42; } }");
        Path b = write(root.resolve("src/b/B.java"), "package b; public class B { public a.A a = new a.A(); }");
        Path out1 = root.resolve("out1");
        Path out2 = root.resolve("out2");

        CompileResult first = compile(List.of(a, b), List.of(), out1, List.of("-g"));
        CompileResult second = compile(List.of(a, b), List.of(), out2, List.of("-g"));

        assertTrue(first.succeeded() && second.succeeded());
        assertArrayEquals(Files.readAllBytes(out1.resolve("a/A.class")), Files.readAllBytes(out2.resolve("a/A.class")));
        assertArrayEquals(Files.readAllBytes(out1.resolve("b/B.class")), Files.readAllBytes(out2.resolve("b/B.class")));
        assertEquals(first.output(), second.output());
    }

    @Test
    void theRecordedCommandIsIdenticalForIdenticalRequests() throws IOException {
        Path source = write(root.resolve("src/hello/Hello.java"), HELLO);
        Path out = root.resolve("out");

        List<String> first = compile(List.of(source), List.of(), out, List.of("-g")).command();
        List<String> second = compile(List.of(source), List.of(), out, List.of("-g")).command();

        assertEquals(first, second);
    }

    // ---- several compiles at the same time ----

    @Test
    void compilesRunningOnSeveralThreadsAtOnceKeepTheirOwnResultsAndDiagnostics() throws Exception {
        int threads = 8;
        List<Path> sources = new ArrayList<>();
        for (int i = 0; i < threads; i++) {
            // Even-numbered classes compile; odd-numbered ones have an error that names the class.
            String body = i % 2 == 0 ? "" : "int broken" + i + " = \"not an int\";";
            sources.add(write(root.resolve("src" + i + "/C" + i + ".java"), "class C" + i + " { " + body + " }"));
        }

        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch start = new CountDownLatch(1);
        try {
            List<Future<CompileResult>> futures = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                Path source = sources.get(i);
                Path out = root.resolve("out" + i);
                futures.add(pool.submit(() -> {
                    start.await(); // all threads compile at the same moment
                    return compile(List.of(source), List.of(), out, List.of());
                }));
            }
            start.countDown();

            for (int i = 0; i < threads; i++) {
                CompileResult result = futures.get(i).get(60, TimeUnit.SECONDS);
                if (i % 2 == 0) {
                    assertTrue(result.succeeded(), result.output());
                    assertTrue(Files.isRegularFile(root.resolve("out" + i + "/C" + i + ".class")));
                } else {
                    assertEquals(1, result.exitCode(), result.output());
                    assertTrue(result.output().contains("C" + i + ".java:1: error:"), result.output());
                }
                for (int other = 1; other < threads; other += 2) {
                    if (other != i) {
                        assertFalse(result.output().contains("C" + other + ".java"),
                                "diagnostics of another compile leaked in: " + result.output());
                    }
                }
            }
        } finally {
            pool.shutdownNow();
        }
    }
}
