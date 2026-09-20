package com.forgegraph.exec;

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/** Task graphs and an instrumented action, shared by the scheduler tests. */
final class Tasks {

    private Tasks() {
    }

    /** {@code graph("a", "", "b", "a")} reads as: a depends on nothing, b depends on a. */
    static Map<String, List<String>> graph(String... taskThenDependencies) {
        Map<String, List<String>> dependencies = new LinkedHashMap<>();
        for (int i = 0; i < taskThenDependencies.length; i += 2) {
            String deps = taskThenDependencies[i + 1];
            dependencies.put(taskThenDependencies[i], deps.isBlank() ? List.of() : List.of(deps.split(",")));
        }
        return dependencies;
    }

    /** d -> {b, c} -> a. */
    static Map<String, List<String>> diamond() {
        return graph("a", "", "b", "a", "c", "a", "d", "b,c");
    }

    /** t0 -> t1 -> ... -> tN, where t0 has no dependencies. */
    static Map<String, List<String>> chain(int length) {
        Map<String, List<String>> dependencies = new TreeMap<>();
        for (int i = 0; i < length; i++) {
            dependencies.put(name(i), i == 0 ? List.of() : List.of(name(i - 1)));
        }
        return dependencies;
    }

    /** {@code count} tasks with no dependencies at all. */
    static Map<String, List<String>> independent(int count) {
        Map<String, List<String>> dependencies = new TreeMap<>();
        for (int i = 0; i < count; i++) {
            dependencies.put(name(i), List.of());
        }
        return dependencies;
    }

    /** A reproducible DAG: task i may depend only on tasks before it, so index order is already topological. */
    static Map<String, List<String>> randomDag(int size, long seed) {
        Random random = new Random(seed);
        Map<String, List<String>> dependencies = new TreeMap<>();
        for (int i = 0; i < size; i++) {
            List<String> deps = new ArrayList<>();
            for (int j = 0; j < i; j++) {
                if (random.nextInt(5) == 0) {
                    deps.add(name(j));
                }
            }
            dependencies.put(name(i), deps);
        }
        return dependencies;
    }

    static String name(int index) {
        return String.format("t%02d", index);
    }

    /**
     * Works out, independently of the scheduler, what every task's state must be: a task runs unless a
     * dependency failed or was itself blocked. Relies on {@code dependencies} being in topological order.
     */
    static Map<String, TaskState> expectedStates(Map<String, List<String>> dependencies, Set<String> failing) {
        Map<String, TaskState> expected = new TreeMap<>();
        dependencies.forEach((task, deps) -> {
            boolean blocked = deps.stream().anyMatch(d -> expected.get(d) != TaskState.SUCCESS);
            expected.put(task, blocked ? TaskState.BLOCKED : failing.contains(task) ? TaskState.FAILED : TaskState.SUCCESS);
        });
        return expected;
    }

    /** Records how tasks actually ran: how many times, how many at once, and what had finished before each start. */
    static final class Recorder implements TaskAction {

        private final Set<String> failing;
        private final TaskAction work;

        private final Map<String, AtomicInteger> invocations = new ConcurrentHashMap<>();
        private final Set<String> finished = ConcurrentHashMap.newKeySet();
        private final Map<String, Set<String>> finishedBeforeStart = new ConcurrentHashMap<>();
        private final Set<String> workerThreads = ConcurrentHashMap.newKeySet();
        private final AtomicInteger running = new AtomicInteger();
        private final AtomicInteger peakRunning = new AtomicInteger();

        Recorder() {
            this(Set.of(), task -> true);
        }

        Recorder(Set<String> failing) {
            this(failing, task -> true);
        }

        /** @param work extra behaviour, e.g. waiting on a barrier; its return value is ignored for failing tasks */
        Recorder(Set<String> failing, TaskAction work) {
            this.failing = Set.copyOf(failing);
            this.work = work;
        }

        @Override
        public boolean run(String taskId) {
            invocations.computeIfAbsent(taskId, key -> new AtomicInteger()).incrementAndGet();
            workerThreads.add(Thread.currentThread().getName());
            finishedBeforeStart.put(taskId, Set.copyOf(finished));
            peakRunning.accumulateAndGet(running.incrementAndGet(), Math::max);
            try {
                work.run(taskId);
                return !failing.contains(taskId);
            } finally {
                running.decrementAndGet();
                finished.add(taskId);
            }
        }

        int invocationsOf(String taskId) {
            AtomicInteger count = invocations.get(taskId);
            return count == null ? 0 : count.get();
        }

        Set<String> started() {
            return new TreeSet<>(invocations.keySet());
        }

        int peakRunning() {
            return peakRunning.get();
        }

        Set<String> workerThreads() {
            return Set.copyOf(workerThreads);
        }

        /** Asserts that every one of {@code dependencies} had finished before {@code taskId} started. */
        void assertStartedAfter(String taskId, String... dependencies) {
            Set<String> before = finishedBeforeStart.get(taskId);
            assertTrue(before != null, taskId + " never started");
            for (String dependency : dependencies) {
                assertTrue(before.contains(dependency),
                        taskId + " started before " + dependency + " finished; finished were " + before);
            }
        }

        /** The task names that had already finished when {@code taskId} started. */
        Set<String> finishedBeforeStartOf(String taskId) {
            return Collections.unmodifiableSet(finishedBeforeStart.getOrDefault(taskId, Set.of()));
        }
    }
}
