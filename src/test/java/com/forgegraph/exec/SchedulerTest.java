package com.forgegraph.exec;

import static com.forgegraph.exec.Tasks.Recorder;
import static com.forgegraph.exec.Tasks.chain;
import static com.forgegraph.exec.Tasks.diamond;
import static com.forgegraph.exec.Tasks.expectedStates;
import static com.forgegraph.exec.Tasks.graph;
import static com.forgegraph.exec.Tasks.independent;
import static com.forgegraph.exec.Tasks.name;
import static com.forgegraph.exec.Tasks.randomDag;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.BrokenBarrierException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * The scheduler on its own, with mock tasks.
 *
 * <p>Concurrency is proved with barriers and latches rather than sleeps: a barrier only opens if the required
 * number of tasks really are inside it at the same moment, so these tests fail outright when the scheduler runs
 * things sequentially instead of merely being slower. Every test runs under a timeout on its own thread, so a
 * scheduler that deadlocked would fail the suite instead of hanging it.
 */
@Timeout(value = 60, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class SchedulerTest {

    private static final int GENEROUS_SECONDS = 20;

    private static ExecutionReport run(Map<String, List<String>> dependencies, int concurrency, TaskAction action) {
        return new Scheduler(concurrency).run(dependencies, action);
    }

    private static Map<String, TaskState> states(ExecutionReport report) {
        Map<String, TaskState> states = new TreeMap<>();
        report.outcomes().forEach(outcome -> states.put(outcome.taskId(), outcome.state()));
        return states;
    }

    /** Waits at a barrier, turning the wait into an unchecked failure if the other tasks never arrive. */
    private static void rendezvous(CyclicBarrier barrier) {
        try {
            barrier.await(GENEROUS_SECONDS, TimeUnit.SECONDS);
        } catch (TimeoutException e) {
            throw new AssertionError("tasks did not run concurrently: the barrier timed out", e);
        } catch (InterruptedException | BrokenBarrierException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError(e);
        }
    }

    private static void await(CountDownLatch latch) {
        try {
            assertTrue(latch.await(GENEROUS_SECONDS, TimeUnit.SECONDS), "timed out waiting for the other task");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError(e);
        }
    }

    // ---- ordering ----

    @Test
    void aLinearChainRunsOneTaskAtATimeInOrder() {
        Recorder recorder = new Recorder();

        ExecutionReport report = run(chain(5), 4, recorder);

        assertEquals(List.of("t00", "t01", "t02", "t03", "t04"), report.succeeded());
        for (int i = 1; i < 5; i++) {
            recorder.assertStartedAfter(name(i), name(i - 1));
        }
        assertEquals(1, recorder.peakRunning(), "a chain cannot overlap however big the pool is");
    }

    @Test
    void independentTasksReallyRunAtTheSameTime() {
        CyclicBarrier allFour = new CyclicBarrier(4);
        Recorder recorder = new Recorder(Set.of(), task -> {
            rendezvous(allFour); // only opens if all four tasks are inside it together
            return true;
        });

        ExecutionReport report = run(independent(4), 4, recorder);

        assertTrue(report.allSucceeded());
        assertEquals(4, recorder.peakRunning());
    }

    @Test
    void aDiamondRunsItsTwoBranchesTogetherAndJoinsOnlyAfterBoth() {
        CyclicBarrier bothBranches = new CyclicBarrier(2);
        Recorder recorder = new Recorder(Set.of(), task -> {
            if (task.equals("b") || task.equals("c")) {
                rendezvous(bothBranches);
            }
            return true;
        });

        ExecutionReport report = run(diamond(), 4, recorder);

        assertTrue(report.allSucceeded());
        recorder.assertStartedAfter("b", "a");
        recorder.assertStartedAfter("c", "a");
        recorder.assertStartedAfter("d", "a", "b", "c");
        assertEquals(2, recorder.peakRunning(), "only the two branches may overlap");
    }

    @Test
    void disconnectedComponentsAllRun() {
        Map<String, List<String>> dependencies = graph(
                "a1", "", "a2", "a1",
                "b1", "", "b2", "b1",
                "lonely", "");
        Recorder recorder = new Recorder();

        ExecutionReport report = run(dependencies, 4, recorder);

        assertEquals(List.of("a1", "a2", "b1", "b2", "lonely"), report.succeeded());
        recorder.assertStartedAfter("a2", "a1");
        recorder.assertStartedAfter("b2", "b1");
        assertEquals(Set.of("a1", "a2", "b1", "b2", "lonely"), recorder.started());
    }

    @Test
    void manyReadyTasksAreAllSubmittedAndRun() {
        Recorder recorder = new Recorder();

        ExecutionReport report = run(independent(40), 4, recorder);

        assertEquals(40, report.succeeded().size());
        assertEquals(40, recorder.started().size());
    }

    @Test
    void aTaskStartsOnlyAfterEveryOneOfItsDependenciesFinished() {
        // fan-in: one task with eight dependencies.
        Map<String, List<String>> dependencies = new TreeMap<>(independent(8));
        List<String> all = new ArrayList<>(dependencies.keySet());
        dependencies.put("join", all);
        Recorder recorder = new Recorder();

        run(dependencies, 8, recorder);

        recorder.assertStartedAfter("join", all.toArray(new String[0]));
    }

    // ---- bounded concurrency ----

    @ParameterizedTest(name = "pool of {0}")
    @ValueSource(ints = {1, 2, 3, 8})
    void concurrencyNeverExceedsTheBound(int bound) {
        CountDownLatch allStarted = new CountDownLatch(bound);
        Recorder recorder = new Recorder(Set.of(), task -> {
            allStarted.countDown();
            await(allStarted); // hold every worker until the pool is saturated
            return true;
        });

        ExecutionReport report = run(independent(40), bound, recorder);

        assertTrue(report.allSucceeded());
        assertEquals(bound, recorder.peakRunning(), "the pool must be saturated but never exceeded");
    }

    @Test
    void aPoolOfOneRunsEverythingSequentially() {
        Recorder recorder = new Recorder();

        ExecutionReport report = run(randomDag(20, 7), 1, recorder);

        assertTrue(report.allSucceeded());
        assertEquals(1, recorder.peakRunning());
    }

    @Test
    void maxConcurrencyMustBeAtLeastOne() {
        assertThrows(IllegalArgumentException.class, () -> new Scheduler(0));
        assertThrows(IllegalArgumentException.class, () -> new Scheduler(-1));
        assertEquals(4, new Scheduler(4).maxConcurrency());
        assertTrue(Scheduler.defaultConcurrency() >= 1);
    }

    // ---- each task runs exactly once ----

    @Test
    void everyTaskRunsExactlyOnce() {
        Recorder recorder = new Recorder();

        run(diamond(), 4, recorder);

        for (String task : diamond().keySet()) {
            assertEquals(1, recorder.invocationsOf(task), task + " ran the wrong number of times");
        }
    }

    @Test
    void aTaskWithSeveralDependenciesRunsOnceEvenWhenTheyFinishTogether() {
        // Eight dependencies release simultaneously, so eight decrements of "join" race to reach zero.
        Map<String, List<String>> dependencies = new TreeMap<>(independent(8));
        dependencies.put("join", new ArrayList<>(independent(8).keySet()));
        CyclicBarrier releaseTogether = new CyclicBarrier(8);
        Recorder recorder = new Recorder(Set.of(), task -> {
            if (!task.equals("join")) {
                rendezvous(releaseTogether);
            }
            return true;
        });

        ExecutionReport report = run(dependencies, 8, recorder);

        assertTrue(report.allSucceeded());
        assertEquals(1, recorder.invocationsOf("join"));
    }

    @Test
    void aDiamondJoinRunsOnceWhicheverBranchFinishesFirst() {
        for (int repeat = 0; repeat < 200; repeat++) {
            Recorder recorder = new Recorder();

            run(diamond(), 4, recorder);

            assertEquals(1, recorder.invocationsOf("d"), "run " + repeat);
        }
    }

    // ---- failure and blocking ----

    @Test
    void aFailedTaskBlocksItsDirectDependents() {
        Recorder recorder = new Recorder(Set.of("a"));

        ExecutionReport report = run(graph("a", "", "b", "a", "c", "a"), 4, recorder);

        assertEquals(List.of("a"), report.failed());
        assertEquals(List.of("b", "c"), report.blocked());
        assertEquals(Set.of("a"), recorder.started(), "no dependent of a failure may run");
        assertEquals(List.of("a"), report.outcomeFor("b").orElseThrow().blockedBy());
    }

    @Test
    void blockingReachesTheWholeChainBelowAFailure() {
        // t00 -> t01 -> ... -> t09, with the very first one failing.
        Recorder recorder = new Recorder(Set.of("t00"));

        ExecutionReport report = run(chain(10), 4, recorder);

        assertEquals(List.of("t00"), report.failed());
        assertEquals(9, report.blocked().size());
        assertEquals(Set.of("t00"), recorder.started());
        // Each blocked task names the one directly above it, not the original failure.
        assertEquals(List.of("t00"), report.outcomeFor("t01").orElseThrow().blockedBy());
        assertEquals(List.of("t08"), report.outcomeFor("t09").orElseThrow().blockedBy());
    }

    @Test
    void aFailureDeepInAChainBlocksOnlyWhatIsBelowIt() {
        Recorder recorder = new Recorder(Set.of("t05"));

        ExecutionReport report = run(chain(10), 4, recorder);

        assertEquals(List.of("t00", "t01", "t02", "t03", "t04"), report.succeeded());
        assertEquals(List.of("t05"), report.failed());
        assertEquals(List.of("t06", "t07", "t08", "t09"), report.blocked());
    }

    @Test
    void independentBranchesStillFinishWhenOneBranchFails() {
        Map<String, List<String>> dependencies = graph(
                "bad", "", "belowBad", "bad",
                "good", "", "belowGood", "good");
        Recorder recorder = new Recorder(Set.of("bad"));

        ExecutionReport report = run(dependencies, 4, recorder);

        assertEquals(List.of("belowGood", "good"), report.succeeded());
        assertEquals(List.of("bad"), report.failed());
        assertEquals(List.of("belowBad"), report.blocked());
    }

    @Test
    void severalFailuresAreAllReportedAndTheirSharedDependentNamesBoth() {
        Recorder recorder = new Recorder(Set.of("a", "b"));

        ExecutionReport report = run(graph("a", "", "b", "", "join", "a,b"), 4, recorder);

        assertEquals(List.of("a", "b"), report.failed());
        assertEquals(List.of("join"), report.blocked());
        assertEquals(List.of("a", "b"), report.outcomeFor("join").orElseThrow().blockedBy(), "both, sorted");
    }

    @Test
    void aDependentIsBlockedWhenOneDependencySucceedsAndAnotherFails() {
        Recorder recorder = new Recorder(Set.of("bad"));

        ExecutionReport report = run(graph("good", "", "bad", "", "join", "good,bad"), 4, recorder);

        assertEquals(List.of("good"), report.succeeded());
        assertEquals(List.of("join"), report.blocked());
        assertEquals(List.of("bad"), report.outcomeFor("join").orElseThrow().blockedBy(),
                "only the dependency that did not succeed");
    }

    // ---- the race between a success and a failure arriving together ----

    @Test
    void theJoinIsBlockedWhenTheSuccessLandsBeforeTheFailure() {
        CountDownLatch goodDone = new CountDownLatch(1);
        Recorder recorder = new Recorder(Set.of("bad"), task -> {
            if (task.equals("good")) {
                goodDone.countDown();
            } else if (task.equals("bad")) {
                await(goodDone); // force the successful decrement to be processed first
            }
            return true;
        });

        ExecutionReport report = run(graph("good", "", "bad", "", "join", "good,bad"), 4, recorder);

        assertEquals(List.of("join"), report.blocked());
        assertEquals(0, recorder.invocationsOf("join"));
    }

    @Test
    void theJoinIsBlockedWhenTheFailureLandsBeforeTheSuccess() {
        CountDownLatch badDone = new CountDownLatch(1);
        Recorder recorder = new Recorder(Set.of("bad"), task -> {
            if (task.equals("bad")) {
                badDone.countDown();
            } else if (task.equals("good")) {
                await(badDone); // force the failure to be processed first
            }
            return true;
        });

        ExecutionReport report = run(graph("good", "", "bad", "", "join", "good,bad"), 4, recorder);

        assertEquals(List.of("join"), report.blocked());
        assertEquals(0, recorder.invocationsOf("join"));
    }

    @Test
    void manySimultaneousFailuresBlockTheirSharedDependentExactlyOnce() {
        Map<String, List<String>> dependencies = new TreeMap<>(independent(8));
        List<String> all = new ArrayList<>(dependencies.keySet());
        dependencies.put("join", all);
        CyclicBarrier failTogether = new CyclicBarrier(8);
        Recorder recorder = new Recorder(new TreeSet<>(all), task -> {
            if (!task.equals("join")) {
                rendezvous(failTogether);
            }
            return true;
        });

        ExecutionReport report = run(dependencies, 8, recorder);

        assertEquals(8, report.failed().size());
        assertEquals(List.of("join"), report.blocked());
        assertEquals(all, report.outcomeFor("join").orElseThrow().blockedBy());
        assertEquals(0, recorder.invocationsOf("join"));
    }

    // ---- exceptions from the action ----

    @Test
    void anActionThatThrowsIsAFailureAndItsCauseIsKept() {
        RuntimeException boom = new IllegalStateException("boom");
        Recorder recorder = new Recorder(Set.of(), task -> {
            if (task.equals("a")) {
                throw boom;
            }
            return true;
        });

        ExecutionReport report = run(graph("a", "", "b", "a", "other", ""), 4, recorder);

        assertEquals(List.of("a"), report.failed());
        assertEquals(List.of("b"), report.blocked());
        assertSame(boom, report.outcomeFor("a").orElseThrow().error(), "the cause must not be swallowed");
        assertEquals(List.of("other"), report.succeeded(), "an unrelated task still runs");
    }

    @Test
    void anErrorThrownByAnActionDoesNotStopTheRunOrLeaveItHanging() {
        Recorder recorder = new Recorder(Set.of(), task -> {
            if (task.equals("t03")) {
                throw new StackOverflowError("simulated");
            }
            return true;
        });

        ExecutionReport report = run(independent(10), 4, recorder);

        assertEquals(List.of("t03"), report.failed());
        assertEquals(9, report.succeeded().size());
        assertNotNull(report.outcomeFor("t03").orElseThrow().error());
    }

    @Test
    void aSuccessfulTaskCarriesNoError() {
        ExecutionReport report = run(independent(2), 2, new Recorder());

        report.outcomes().forEach(outcome -> assertNull(outcome.error()));
    }

    // ---- shutting the pool down ----

    @Test
    void workerThreadsAreGoneOnceRunReturns() throws InterruptedException {
        Recorder recorder = new Recorder(Set.of(), task -> {
            assertTrue(Thread.currentThread().isDaemon(), "workers must be daemon threads");
            assertTrue(Thread.currentThread().getName().startsWith(Scheduler.THREAD_NAME_PREFIX));
            return true;
        });

        run(independent(8), 4, recorder);

        assertFalse(recorder.workerThreads().isEmpty());
        assertNoLiveThreads(recorder.workerThreads());
    }

    @Test
    void workerThreadsAreGoneEvenWhenTheGraphTurnsOutToBeCyclic() throws InterruptedException {
        // The cycle is only discovered after the runnable part of the graph has been executed.
        Recorder recorder = new Recorder();
        Map<String, List<String>> cyclic = graph("free", "", "a", "b", "b", "a");

        assertThrows(IllegalArgumentException.class, () -> run(cyclic, 4, recorder));

        assertNoLiveThreads(recorder.workerThreads());
    }

    @Test
    void workerThreadsAreGoneWhenATaskThrows() throws InterruptedException {
        Recorder recorder = new Recorder(Set.of(), task -> {
            throw new IllegalStateException("boom");
        });

        run(independent(4), 4, recorder);

        assertNoLiveThreads(recorder.workerThreads());
    }

    private static void assertNoLiveThreads(Set<String> names) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(GENEROUS_SECONDS);
        Set<String> alive;
        do {
            alive = new TreeSet<>(names);
            Set<String> live = new TreeSet<>();
            Thread.getAllStackTraces().keySet().forEach(thread -> {
                if (thread.isAlive()) {
                    live.add(thread.getName());
                }
            });
            alive.retainAll(live);
            if (alive.isEmpty()) {
                return;
            }
            Thread.sleep(20);
        } while (System.nanoTime() < deadline);
        throw new AssertionError("worker threads outlived the run: " + alive);
    }

    // ---- interruption ----

    @Test
    void interruptingTheCallerStopsTheRunAndReportsWhatHadFinished() throws InterruptedException {
        CountDownLatch firstStarted = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        Recorder recorder = new Recorder(Set.of(), task -> {
            firstStarted.countDown();
            await(release);
            return true;
        });
        AtomicReference<SchedulerInterruptedException> thrown = new AtomicReference<>();
        Thread caller = new Thread(() -> {
            try {
                run(chain(4), 1, recorder);
            } catch (SchedulerInterruptedException e) {
                thrown.set(e);
            }
        });

        caller.start();
        assertTrue(firstStarted.await(GENEROUS_SECONDS, TimeUnit.SECONDS));
        caller.interrupt();
        caller.join(TimeUnit.SECONDS.toMillis(GENEROUS_SECONDS));
        release.countDown();

        assertFalse(caller.isAlive(), "the caller must not be stuck");
        assertNotNull(thrown.get(), "interruption must be reported, not swallowed");
        assertTrue(thrown.get().partialReport().outcomes().size() < 4, "the run did not finish");
    }

    // ---- invalid input ----

    @Test
    void aCycleIsRejected() {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> run(graph("a", "c", "b", "a", "c", "b"), 4, new Recorder()));

        assertTrue(e.getMessage().contains("cycle"), e.getMessage());
    }

    @Test
    void aDependencyThatIsNotATaskIsRejected() {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> run(graph("a", "ghost"), 4, new Recorder()));

        assertTrue(e.getMessage().contains("ghost"), e.getMessage());
    }

    @Test
    void aSelfDependencyIsRejected() {
        assertThrows(IllegalArgumentException.class, () -> run(graph("a", "a"), 4, new Recorder()));
    }

    @Test
    void anEmptyGraphDoesNothing() {
        ExecutionReport report = run(Map.of(), 4, new Recorder());

        assertEquals(List.of(), report.outcomes());
        assertTrue(report.allSucceeded());
    }

    @Test
    void duplicateAndUnsortedDependenciesAreTolerated() {
        Map<String, List<String>> dependencies = new HashMap<>();
        dependencies.put("a", List.of());
        dependencies.put("b", List.of());
        dependencies.put("c", List.of("b", "a", "b", "a"));
        Recorder recorder = new Recorder();

        ExecutionReport report = run(dependencies, 4, recorder);

        assertTrue(report.allSucceeded());
        assertEquals(1, recorder.invocationsOf("c"));
    }

    // ---- determinism ----

    @Test
    void theReportIsOrderedByTaskIdNotByWhateverFinishedFirst() {
        ExecutionReport report = run(independent(20), 8, new Recorder());

        List<String> ids = report.outcomes().stream().map(TaskOutcome::taskId).toList();
        assertEquals(new ArrayList<>(new TreeSet<>(ids)), ids);
    }

    @Test
    void repeatedRunsOfTheSameGraphGiveIdenticalStates() {
        Map<String, List<String>> dependencies = randomDag(25, 3);
        Set<String> failing = Set.of(name(4), name(11));
        Map<String, TaskState> first = states(run(dependencies, 8, new Recorder(failing)));

        for (int repeat = 0; repeat < 30; repeat++) {
            assertEquals(first, states(run(dependencies, 8, new Recorder(failing))), "run " + repeat);
        }
        assertEquals(expectedStates(dependencies, failing), first);
    }

    @Test
    void theSameGraphGivesTheSameResultWhateverThePoolSize() {
        Map<String, List<String>> dependencies = randomDag(25, 9);
        Set<String> failing = Set.of(name(2), name(13), name(20));

        Map<String, TaskState> sequential = states(run(dependencies, 1, new Recorder(failing)));

        for (int concurrency : List.of(2, 3, 8, 16)) {
            assertEquals(sequential, states(run(dependencies, concurrency, new Recorder(failing))),
                    "pool of " + concurrency);
        }
        assertEquals(expectedStates(dependencies, failing), sequential);
    }

    @Test
    void manyRandomGraphsWithRandomFailuresAllMatchTheExpectedStates() {
        int graphsWithBlocking = 0;
        for (long seed = 0; seed < 60; seed++) {
            Map<String, List<String>> dependencies = randomDag(20, seed);
            Set<String> failing = new TreeSet<>();
            for (String task : dependencies.keySet()) {
                if (Math.floorMod(task.hashCode() * 31L + seed, 11) == 0) {
                    failing.add(task);
                }
            }
            Recorder recorder = new Recorder(failing);

            ExecutionReport report = run(dependencies, 8, recorder);

            Map<String, TaskState> expected = expectedStates(dependencies, failing);
            String where = "seed " + seed;
            assertEquals(expected, states(report), where);
            // Nothing that should have been blocked was ever started.
            expected.forEach((task, state) -> {
                if (state == TaskState.BLOCKED) {
                    assertEquals(0, recorder.invocationsOf(task), task + " ran although blocked, " + where);
                } else {
                    assertEquals(1, recorder.invocationsOf(task), task + ", " + where);
                }
            });
            if (expected.containsValue(TaskState.BLOCKED)) {
                graphsWithBlocking++;
            }
        }
        assertTrue(graphsWithBlocking > 20, "the random graphs must actually exercise blocking");
    }

    @Test
    void repeatedRunsUnderContentionNeverLoseOrDuplicateATask() {
        Map<String, List<String>> dependencies = randomDag(30, 21);

        for (int repeat = 0; repeat < 40; repeat++) {
            Map<String, Integer> counts = new ConcurrentHashMap<>();
            ExecutionReport report = run(dependencies, 8,
                    task -> counts.merge(task, 1, Integer::sum) == 1);

            assertTrue(report.allSucceeded(), "run " + repeat);
            assertEquals(dependencies.size(), counts.size());
            counts.forEach((task, count) -> assertEquals(1, count, task + " ran more than once"));
        }
    }
}
