package com.forgegraph.audit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.forgegraph.compile.CompileResult;
import com.forgegraph.engine.BuildEngine;
import com.forgegraph.engine.FakeCompiler;
import com.forgegraph.engine.RunResult;
import com.forgegraph.engine.TestProject;
import com.forgegraph.exec.TaskState;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * Limitations that were found by the audit and deliberately NOT changed, because removing them means a new feature
 * (a lock file, or a manifest of file hashes) rather than fixing a defect. They are pinned here so that the audit
 * report describes verified behaviour and not an assumption. If one of these tests starts failing because the
 * behaviour was improved, that is good news: update the test and the documentation together.
 */
@Timeout(value = 120, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class KnownLimitationsAuditTest {

    private static final int WAIT_SECONDS = 30;

    @TempDir
    Path root;

    private static void await(CountDownLatch latch) {
        try {
            assertTrue(latch.await(WAIT_SECONDS, TimeUnit.SECONDS), "timed out");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError(e);
        }
    }

    private static void write(Path file, String content) {
        try {
            Files.writeString(file, content);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    @Test
    void artifactContentsAreNotHashedSoAnIntactStampVouchesForDamagedFiles() throws IOException {
        TestProject.chain(root);
        new BuildEngine(root, FakeCompiler.succeeding(), 2).run();
        Files.delete(root.resolve(".forgegraph/artifacts/core/S.class")); // damage the artifact, leave its stamp

        RunResult result = new BuildEngine(root, FakeCompiler.succeeding(), 2).run();

        // The cache verifies that an artifact was promoted completely for this fingerprint (directory plus stamp).
        // It does not re-hash the class files, so damage made behind ForgeGraph's back inside an artifact is not
        // noticed; 'build clean' is the remedy. Detecting it would need a manifest of file hashes in the state.
        assertEquals(TaskState.SKIPPED, result.reports().stream().filter(r -> r.target().equals("core")).findFirst().orElseThrow().state());
    }

    @Test
    void twoOverlappingRunsOnOneCacheShareAStagingDirectoryAndCanComposeOneArtifactFromTwoCompiles() throws Exception {
        // ForgeGraph takes no lock, so two runs on the same project at the same time are unsupported. This shows why:
        // the staging directory of a target is one fixed path, and both runs compile into it.
        new TestProject(root).targets("core", "");
        CountDownLatch aWroteFirstFile = new CountDownLatch(1);
        CountDownLatch bWroteFirstFile = new CountDownLatch(1);
        CountDownLatch releaseA = new CountDownLatch(1);
        CountDownLatch releaseB = new CountDownLatch(1);

        FakeCompiler compilerA = FakeCompiler.of(request -> {
            write(request.outputDir().resolve("FromA1.class"), "a1");
            aWroteFirstFile.countDown();
            await(releaseA);
            write(request.outputDir().resolve("FromA2.class"), "a2"); // lands in whatever directory is at this path now
            return new CompileResult(0, "", List.of("fake"));
        });
        FakeCompiler compilerB = FakeCompiler.of(request -> {
            write(request.outputDir().resolve("FromB1.class"), "b1");
            bWroteFirstFile.countDown();
            await(releaseB);
            return new CompileResult(0, "", List.of("fake"));
        });
        AtomicReference<RunResult> resultA = new AtomicReference<>();
        AtomicReference<RunResult> resultB = new AtomicReference<>();
        Thread runA = new Thread(() -> resultA.set(new BuildEngine(root, compilerA, 1).run()));
        Thread runB = new Thread(() -> resultB.set(new BuildEngine(root, compilerB, 1).run()));

        runA.start();
        await(aWroteFirstFile);
        runB.start();                 // wipes and recreates staging/core, which run A is still compiling into
        await(bWroteFirstFile);
        releaseA.countDown();         // run A now finishes, writing into the directory that run B is using
        runA.join(TimeUnit.SECONDS.toMillis(WAIT_SECONDS));
        releaseB.countDown();
        runB.join(TimeUnit.SECONDS.toMillis(WAIT_SECONDS));

        Set<String> artifactFiles = new TreeSet<>();
        try (Stream<Path> files = Files.list(root.resolve(".forgegraph/artifacts/core"))) {
            files.forEach(f -> artifactFiles.add(f.getFileName().toString()));
        }
        assertEquals(new TreeSet<>(Set.of("FromA2.class", "FromB1.class", ".forgegraph-fingerprint")), artifactFiles,
                "one artifact holding output of both compiles (and none of run A's first file, which run B wiped)");
        assertEquals(TaskState.SUCCESS, resultA.get().reports().get(0).state(), "the run that promoted first records its build");
        assertEquals(TaskState.FAILED, resultB.get().reports().get(0).state(),
                "the run that lost the staging directory fails loudly instead of recording a second build");
        // ...and the next run trusts the recorded artifact.
        assertEquals(TaskState.SKIPPED, new BuildEngine(root, FakeCompiler.succeeding(), 1).run().reports().get(0).state());
    }
}
