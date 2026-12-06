package com.forgegraph.audit;

import static com.forgegraph.compile.Javac.write;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.forgegraph.cache.BuildState;
import com.forgegraph.cache.StateStore;
import com.forgegraph.cli.Cli;
import com.forgegraph.cli.Main;
import com.forgegraph.compile.CompileResult;
import com.forgegraph.engine.BuildEngine;
import com.forgegraph.engine.CacheStatus;
import com.forgegraph.engine.FakeCompiler;
import com.forgegraph.engine.RunResult;
import com.forgegraph.engine.TestProject;
import com.forgegraph.exec.SchedulerInterruptedException;
import com.forgegraph.exec.TaskState;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.BooleanSupplier;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.api.io.TempDir;

/**
 * Interrupted builds. Specification section 10: tasks in flight may finish or die, metadata is written only for tasks
 * that completed successfully, and the next run recalculates safely. Both an in-process interruption and a real
 * SIGINT delivered to a real JVM in the middle of a compile are checked.
 */
@Timeout(value = 240, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class InterruptAuditTest {

    private static final int WAIT_SECONDS = 30;

    @TempDir
    Path root;

    /** Holds the hanging annotation processor and its bookkeeping files; a separate directory so the project stays clean. */
    @TempDir
    Path scratch;

    private static void await(CountDownLatch latch) {
        try {
            assertTrue(latch.await(WAIT_SECONDS, TimeUnit.SECONDS), "timed out");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError(e);
        }
    }

    private static boolean waitUntil(BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(WAIT_SECONDS);
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) {
                return true;
            }
            Thread.sleep(5); // polling the filesystem: the only observable for "has the state been saved yet"
        }
        return condition.getAsBoolean();
    }

    // =====================================================================================================
    // In-process
    // =====================================================================================================

    @Test
    void anInterruptedBuildKeepsWhatFinishedNeverStartsDependentsAndRecoversOnTheNextRun() throws Exception {
        TestProject project = new TestProject(root).targets("fast1", "", "fast2", "", "slow", "", "after", "slow");
        CountDownLatch slowStarted = new CountDownLatch(1);
        CountDownLatch releaseSlow = new CountDownLatch(1);
        Set<String> compiled = ConcurrentHashMap.newKeySet();
        FakeCompiler compiler = FakeCompiler.of(request -> {
            String target = FakeCompiler.targetOf(request);
            compiled.add(target);
            try {
                if (target.equals("slow")) {
                    slowStarted.countDown();
                    try {
                        releaseSlow.await(WAIT_SECONDS, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        // A real javac cannot be interrupted either: it carries on and finishes.
                    }
                }
                Files.writeString(request.outputDir().resolve("S.class"), "ok");
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
            return new CompileResult(0, "", List.of("fake"));
        });
        AtomicInteger code = new AtomicInteger(-1);
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        Thread caller = new Thread(() -> code.set(new Cli(new BuildEngine(root, compiler, 4),
                new PrintStream(new ByteArrayOutputStream()), new PrintStream(err, true, StandardCharsets.UTF_8)).run("run")));
        StateStore store = new StateStore(root.resolve(".forgegraph"));

        caller.start();
        await(slowStarted);
        assertTrue(waitUntil(() -> store.load().records().keySet().containsAll(Set.of("fast1", "fast2"))),
                "the two fast targets must have completed and been recorded before the interruption");
        caller.interrupt();
        caller.join(TimeUnit.SECONDS.toMillis(WAIT_SECONDS));
        assertFalse(caller.isAlive(), "the interrupted caller must return");
        assertEquals(Cli.EXIT_INTERRUPTED, code.get());
        assertEquals("Error: Build interrupted\n", err.toString(StandardCharsets.UTF_8));

        // The orphaned compile is allowed to finish (specification: "may finish or die"); let it, then check.
        releaseSlow.countDown();
        // Its last step is saving the state, which comes after the staging directory is promoted away. Wait for that
        // last step: starting another run while it is still saving would put two writers on one cache.
        assertTrue(waitUntil(() -> store.load().records().containsKey("slow")), "the orphan must finish completely");

        assertFalse(compiled.contains("after"), "a dependent of an unfinished target must never start");
        assertFalse(Files.exists(root.resolve(".forgegraph/artifacts/after")));
        BuildState state = store.load();
        assertFalse(state.records().containsKey("after"));
        CacheStatus status = new BuildEngine(root, FakeCompiler.succeeding(), 1).status();
        assertTrue(status.targets().stream().allMatch(t -> t.artifactValid()), "every recorded target has a valid artifact");

        // The next run recalculates: what finished is reused, everything else is built.
        RunResult recovered = new BuildEngine(root, FakeCompiler.succeeding(), 4).run();
        assertTrue(recovered.succeeded());
        assertEquals(TaskState.SKIPPED, recovered.reports().stream().filter(r -> r.target().equals("fast1")).findFirst().orElseThrow().state());
        assertEquals(TaskState.SKIPPED, recovered.reports().stream().filter(r -> r.target().equals("fast2")).findFirst().orElseThrow().state());
        assertEquals(TaskState.SUCCESS, recovered.reports().stream().filter(r -> r.target().equals("after")).findFirst().orElseThrow().state());
        assertTrue(new BuildEngine(root, FakeCompiler.succeeding(), 4).run().reports().stream().allMatch(r -> r.state() == TaskState.SKIPPED));
        assertEquals(List.of(), listStaging());
        assertNotNull(project);
    }

    @Test
    void anInterruptedBuildThrowsWithAPartialReportThatOnlyNamesFinishedTargets() throws Exception {
        new TestProject(root).targets("a", "", "b", "a");
        CountDownLatch inCompile = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        FakeCompiler compiler = FakeCompiler.succeedingAfter(target -> {
            inCompile.countDown();
            try {
                release.await(WAIT_SECONDS, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                // carry on, as javac would
            }
        });
        AtomicReference<Throwable> thrown = new AtomicReference<>();
        Thread caller = new Thread(() -> {
            try {
                new BuildEngine(root, compiler, 2).run();
            } catch (Throwable t) {
                thrown.set(t);
            }
        });

        caller.start();
        await(inCompile);
        caller.interrupt();
        caller.join(TimeUnit.SECONDS.toMillis(WAIT_SECONDS));
        release.countDown();
        assertTrue(waitUntil(() -> new StateStore(root.resolve(".forgegraph")).load().records().containsKey("a")),
                "let the orphaned compile finish before the temporary directory is removed");

        assertTrue(thrown.get() instanceof SchedulerInterruptedException, String.valueOf(thrown.get()));
        assertEquals(List.of(), ((SchedulerInterruptedException) thrown.get()).partialReport().outcomes(),
                "nothing had finished, so nothing may be reported as done");
    }

    private List<String> listStaging() throws IOException {
        Path staging = root.resolve(".forgegraph/staging");
        if (!Files.isDirectory(staging)) {
            return List.of();
        }
        try (Stream<Path> entries = Files.list(staging)) {
            return entries.map(p -> p.getFileName().toString()).sorted().toList();
        }
    }

    // =====================================================================================================
    // A real SIGINT to a real JVM in the middle of a real compile
    // =====================================================================================================

    private static boolean isUnix() {
        String os = System.getProperty("os.name").toLowerCase();
        return os.contains("mac") || os.contains("linux");
    }

    private static boolean perlAvailable() {
        try {
            Process p = new ProcessBuilder("perl", "-e", "exit 0").start();
            return p.waitFor(10, TimeUnit.SECONDS) && p.exitValue() == 0;
        } catch (Exception e) {
            return false;
        }
    }

    private static Map<String, String> snapshot(Path dir) throws IOException {
        Map<String, String> files = new TreeMap<>();
        if (!Files.isDirectory(dir)) {
            return files;
        }
        try (Stream<Path> walk = Files.walk(dir)) {
            for (Path path : (Iterable<Path>) walk::iterator) {
                if (Files.isRegularFile(path)) {
                    files.put(dir.relativize(path).toString(), Base64.getEncoder().encodeToString(Files.readAllBytes(path)));
                }
            }
        }
        return files;
    }

    @Test
    @EnabledIf("com.forgegraph.compile.Javac#isAvailable")
    void aRealSigintDuringACompileExitsWith130LeavesTheCacheUntouchedAndTheNextRunRecovers() throws Exception {
        assumeTrue(isUnix() && perlAvailable(), "needs a POSIX system with perl to reset the signal disposition");

        // A first, real, successful build, so there is an old artifact and record that the interrupted build must not harm.
        write(root.resolve("build.json"), "{\"targets\": [{\"name\": \"app\", \"sourceDirs\": [\"src\"]}]}");
        write(root.resolve("src/app/App.java"), "package app; public class App { public int one() { return 1; } }");
        ByteArrayOutputStream firstOut = new ByteArrayOutputStream();
        assertEquals(0, new Cli(BuildEngine.forProject(root), new PrintStream(firstOut, true, StandardCharsets.UTF_8),
                new PrintStream(new ByteArrayOutputStream())).run("run"), firstOut.toString(StandardCharsets.UTF_8));
        byte[] stateBefore = Files.readAllBytes(root.resolve(".forgegraph/state.json"));
        Map<String, String> artifactBefore = snapshot(root.resolve(".forgegraph/artifacts/app"));

        // How the test catches the build in the middle of a compile:
        // the compiler runs inside the ForgeGraph JVM, so we cannot swap it for a fake program. Instead we give javac
        // a tiny annotation processor (through the target's compiler flags). javac calls the processor while it is
        // compiling; the processor creates a "ready" file and then sleeps. Once the test sees the file, it knows the
        // build is stuck inside javac, and it sends SIGINT to the ForgeGraph JVM.
        Path processorDir = Files.createDirectories(scratch.resolve("processor"));
        Path readyFile = scratch.resolve("compile.ready");
        Path processorSource = write(processorDir.resolve("Hang.java"), """
                import java.nio.file.*;
                import java.util.Set;
                import javax.annotation.processing.*;
                import javax.lang.model.SourceVersion;
                import javax.lang.model.element.TypeElement;

                @SupportedAnnotationTypes("*")
                public class Hang extends AbstractProcessor {
                    @Override
                    public SourceVersion getSupportedSourceVersion() {
                        return SourceVersion.latestSupported();
                    }

                    @Override
                    public boolean process(Set<? extends TypeElement> annotations, RoundEnvironment round) {
                        try {
                            Files.createFile(Path.of(System.getenv("COMPILE_READY_FILE")));
                            Thread.sleep(300_000);
                        } catch (Exception e) {
                            throw new RuntimeException(e);
                        }
                        return false;
                    }
                }
                """);
        Process javac = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "javac").toString(),
                "-d", processorDir.toString(), processorSource.toString()).redirectErrorStream(true).start();
        String javacOutput = new String(javac.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertEquals(0, javac.waitFor(), javacOutput);

        // The source changes, and the target now runs the hanging processor while it compiles.
        write(root.resolve("src/app/App.java"), "package app; public class App { public int two() { return 2; } }");
        write(root.resolve("build.json"), "{\"targets\": [{\"name\": \"app\", \"sourceDirs\": [\"src\"], \"compilerFlags\": "
                + "[\"-processorpath\", \"" + processorDir + "\", \"-processor\", \"Hang\"]}]}");

        List<String> command = new ArrayList<>(List.of("perl", "-e", "$SIG{INT}='DEFAULT'; exec @ARGV",
                Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-cp", System.getProperty("java.class.path"), Main.class.getName(), "run"));
        ProcessBuilder builder = new ProcessBuilder(command).directory(root.toFile())
                .redirectOutput(scratch.resolve("out.txt").toFile()).redirectError(scratch.resolve("err.txt").toFile());
        builder.environment().put("COMPILE_READY_FILE", readyFile.toString());
        Process process = builder.start();
        try {
            assertTrue(waitUntil(() -> Files.exists(readyFile)), "the build never reached the compiler");

            new ProcessBuilder("kill", "-INT", Long.toString(process.pid())).start().waitFor();

            assertTrue(process.waitFor(WAIT_SECONDS, TimeUnit.SECONDS), "the build did not stop on SIGINT");
            assertEquals(130, process.exitValue(), "the conventional exit code for SIGINT");
        } finally {
            process.destroyForcibly(); // the compile ran inside this process, so nothing else can outlive it
        }

        // Back to the original configuration, without the hanging processor.
        write(root.resolve("build.json"), "{\"targets\": [{\"name\": \"app\", \"sourceDirs\": [\"src\"]}]}");
        assertArrayEquals(stateBefore, Files.readAllBytes(root.resolve(".forgegraph/state.json")),
                "metadata is written only for tasks that completed: an interrupted one must not change it");
        assertEquals(artifactBefore, snapshot(root.resolve(".forgegraph/artifacts/app")), "the old artifact is untouched");

        // The next run, with the real compiler again, safely recalculates.
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        int code = new Cli(BuildEngine.forProject(root), new PrintStream(out, true, StandardCharsets.UTF_8),
                new PrintStream(new ByteArrayOutputStream())).run("run");
        assertEquals(0, code, out.toString(StandardCharsets.UTF_8));
        assertEquals("REBUILT  app  source fingerprint changed (sources or compiler flags)\n\n"
                + "Summary: 1 rebuilt, 0 skipped, 0 failed, 0 blocked\n", out.toString(StandardCharsets.UTF_8));
        assertEquals(List.of(), listStaging(), "the abandoned staging directory was cleared");
    }
}
