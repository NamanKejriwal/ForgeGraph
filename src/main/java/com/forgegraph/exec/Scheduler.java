package com.forgegraph.exec;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Deque;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Runs a directed acyclic graph of tasks on a bounded thread pool: tasks with no unfinished dependency run
 * concurrently, and a task starts only once every one of its dependencies has succeeded.
 *
 * <h2>How it works</h2>
 * Every task holds an {@link AtomicInteger} in-degree: the number of dependencies that have not yet succeeded.
 * Tasks whose in-degree is already zero are submitted immediately. When a task succeeds, the in-degree of each
 * of its dependents is decremented, and any that reaches zero is submitted at once.
 *
 * <h2>Why failure propagation needs no extra machinery</h2>
 * <b>The in-degree is decremented only on success.</b> A task's in-degree can therefore reach zero only if
 * every one of its dependencies succeeded, so "in-degree is zero" and "all dependencies succeeded" are the same
 * statement. A dependent of a failed task never reaches zero and is never submitted, and because that dependent
 * never succeeds either, its own dependents never reach zero. Blocking is transitive automatically. Nothing has
 * to race to withdraw a task that was already queued, because it was never queued.
 *
 * <h2>Why the bookkeeping cannot race</h2>
 * Worker threads do exactly two things: run the action, and hand a completion record to a queue. <b>All
 * scheduling decisions happen on the thread that called {@link #run}</b>, which processes completions one at a
 * time. Decrements, readiness checks and submissions are therefore serial, and the "decrement to zero" and
 * "submit" steps cannot be separated by another thread. The in-degrees are atomic as the specification requires
 * (section 7.3) and would stay correct if the bookkeeping ever moved onto the workers, but the guarantee this
 * class relies on is the simpler one: a single bookkeeping thread. Handing a completion over costs microseconds
 * against a compile that costs hundreds of milliseconds, so the parallelism that matters is unaffected.
 *
 * <h2>Why it cannot deadlock</h2>
 * Workers never wait for each other or for the scheduler; besides running the action they only ever add to an
 * unbounded queue. The calling thread waits only while at least one worker is still running, and every worker adds
 * exactly one completion, including when the action throws. Every wait is therefore matched by a completion that is
 * guaranteed to come. (The action itself may take locks of its own: the build's action briefly holds one around the
 * state file. That is outside this protocol, and it is only ever held around file I/O.)
 *
 * <p>The thread pool is always shut down before {@link #run} returns, on every path.
 */
public final class Scheduler {

    /** Distinguishes the worker threads of different schedulers in stack traces and in tests. */
    private static final AtomicInteger SCHEDULER_COUNT = new AtomicInteger();

    static final String THREAD_NAME_PREFIX = "forgegraph-worker-";

    private final int maxConcurrency;

    /**
     * @param maxConcurrency the most tasks that may run at once; the pool never grows beyond this, so worker
     *                       threads cannot be created without limit (specification section 7.2)
     */
    public Scheduler(int maxConcurrency) {
        if (maxConcurrency < 1) {
            throw new IllegalArgumentException("maxConcurrency must be at least 1, but was " + maxConcurrency);
        }
        this.maxConcurrency = maxConcurrency;
    }

    /** One worker per available processor. */
    public static int defaultConcurrency() {
        return Runtime.getRuntime().availableProcessors();
    }

    public int maxConcurrency() {
        return maxConcurrency;
    }

    /**
     * Runs every task in {@code dependencies} that is reachable without passing through a failure.
     *
     * @param dependencies every task mapped to the tasks it depends on; every dependency named must itself be a
     *                     key, and the graph must be acyclic
     * @param action       the work to run for a task
     * @return one outcome per task, sorted by task id
     * @throws IllegalArgumentException      if a dependency is not a task, or the graph contains a cycle
     * @throws SchedulerInterruptedException if the calling thread is interrupted while tasks are in flight
     */
    public ExecutionReport run(Map<String, ? extends Collection<String>> dependencies, TaskAction action) {
        Map<String, List<String>> dependenciesOf = validated(dependencies);
        Map<String, List<String>> dependentsOf = reverseIndex(dependenciesOf);

        // Every one of these is touched by the calling thread alone.
        Map<String, AtomicInteger> inDegree = new TreeMap<>();
        Map<String, TaskState> states = new TreeMap<>();
        Map<String, Throwable> errors = new TreeMap<>();
        Set<String> submitted = new HashSet<>();
        dependenciesOf.forEach((task, deps) -> {
            inDegree.put(task, new AtomicInteger(deps.size()));
            states.put(task, TaskState.PENDING);
        });

        BlockingQueue<Completion> completions = new LinkedBlockingQueue<>();
        ExecutorService pool = Executors.newFixedThreadPool(maxConcurrency, threadFactory());
        int inFlight = 0;
        try {
            for (String task : dependenciesOf.keySet()) { // sorted, so submission order never varies
                if (inDegree.get(task).get() == 0) {
                    submit(pool, completions, action, task, submitted);
                    inFlight++;
                }
            }

            while (inFlight > 0) {
                Completion completion = completions.take();
                inFlight--;

                if (states.put(completion.taskId(), completion.state()) != TaskState.PENDING) {
                    throw new IllegalStateException("Task '" + completion.taskId() + "' ran more than once");
                }
                if (completion.error() != null) {
                    errors.put(completion.taskId(), completion.error());
                }
                if (completion.state() != TaskState.SUCCESS) {
                    continue; // no decrement: every dependent stays above zero and is never submitted
                }
                for (String dependent : dependentsOf.get(completion.taskId())) {
                    if (inDegree.get(dependent).decrementAndGet() == 0) {
                        submit(pool, completions, action, dependent, submitted);
                        inFlight++;
                    }
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            pool.shutdownNow();
            throw new SchedulerInterruptedException(
                    "Interrupted with " + inFlight + " task(s) still running", partialReport(states, errors));
        } finally {
            pool.shutdown();
        }
        return report(states, errors, dependenciesOf, dependentsOf);
    }

    /** Called only from the calling thread, so the guard against submitting a task twice needs no locking. */
    private static void submit(
            ExecutorService pool,
            BlockingQueue<Completion> completions,
            TaskAction action,
            String task,
            Set<String> submitted) {
        if (!submitted.add(task)) {
            throw new IllegalStateException("Task '" + task + "' was submitted twice");
        }
        pool.execute(() -> {
            boolean succeeded = false;
            Throwable error = null;
            try {
                succeeded = action.run(task);
            } catch (Throwable t) {
                error = t; // a failing task must not take the build down, but its cause must survive
            } finally {
                // The queue is unbounded, so this always succeeds: the calling thread always learns the task is
                // over, even if the action threw, and can never be left waiting for a completion that never comes.
                completions.add(new Completion(task, succeeded ? TaskState.SUCCESS : TaskState.FAILED, error));
            }
        });
    }

    /**
     * Turns the recorded states into the final report. Tasks that never ran are blocked; which dependencies to
     * name as the blockers is worked out here rather than while things were running, so the answer cannot depend
     * on the order the workers happened to finish in.
     */
    private static ExecutionReport report(
            Map<String, TaskState> states,
            Map<String, Throwable> errors,
            Map<String, List<String>> dependenciesOf,
            Map<String, List<String>> dependentsOf) {
        Set<String> blocked = new TreeSet<>();
        Deque<String> queue = new ArrayDeque<>();
        states.forEach((task, state) -> {
            if (state == TaskState.FAILED) {
                queue.add(task);
            }
        });
        while (!queue.isEmpty()) {
            for (String dependent : dependentsOf.get(queue.poll())) {
                if (blocked.add(dependent)) {
                    queue.add(dependent);
                }
            }
        }

        List<TaskOutcome> outcomes = new ArrayList<>();
        for (Map.Entry<String, TaskState> entry : states.entrySet()) {
            String task = entry.getKey();
            if (entry.getValue().isTerminal()) {
                // A task that ran had every dependency succeed, so it can never also be blocked.
                outcomes.add(new TaskOutcome(task, entry.getValue(), List.of(), errors.get(task)));
            } else if (blocked.contains(task)) {
                List<String> blockers = dependenciesOf.get(task).stream()
                        .filter(dependency -> states.get(dependency) != TaskState.SUCCESS)
                        .toList();
                outcomes.add(new TaskOutcome(task, TaskState.BLOCKED, blockers, null));
            } else {
                throw new IllegalArgumentException(
                        "Task '" + task + "' could never become ready: the dependencies contain a cycle");
            }
        }
        return new ExecutionReport(outcomes);
    }

    /** What was decided before an interruption. Tasks that had not finished are simply absent. */
    private static ExecutionReport partialReport(Map<String, TaskState> states, Map<String, Throwable> errors) {
        List<TaskOutcome> outcomes = new ArrayList<>();
        states.forEach((task, state) -> {
            if (state.isTerminal()) {
                outcomes.add(new TaskOutcome(task, state, List.of(), errors.get(task)));
            }
        });
        return new ExecutionReport(outcomes);
    }

    /** Copies the caller's map into sorted, duplicate-free lists and rejects dependencies that are not tasks. */
    private static Map<String, List<String>> validated(Map<String, ? extends Collection<String>> dependencies) {
        Map<String, List<String>> copy = new TreeMap<>();
        dependencies.forEach((task, deps) -> copy.put(task, List.copyOf(new TreeSet<>(deps))));
        for (Map.Entry<String, List<String>> entry : copy.entrySet()) {
            for (String dependency : entry.getValue()) {
                if (dependency.equals(entry.getKey())) {
                    throw new IllegalArgumentException("'" + entry.getKey() + "' depends on itself");
                }
                if (!copy.containsKey(dependency)) {
                    throw new IllegalArgumentException(
                            "'" + entry.getKey() + "' depends on '" + dependency + "', which is not a task");
                }
            }
        }
        return copy;
    }

    private static Map<String, List<String>> reverseIndex(Map<String, List<String>> dependenciesOf) {
        Map<String, List<String>> dependentsOf = new TreeMap<>();
        dependenciesOf.keySet().forEach(task -> dependentsOf.put(task, new ArrayList<>()));
        dependenciesOf.forEach((task, deps) -> deps.forEach(dependency -> dependentsOf.get(dependency).add(task)));
        return dependentsOf;
    }

    private static ThreadFactory threadFactory() {
        String prefix = THREAD_NAME_PREFIX + SCHEDULER_COUNT.incrementAndGet() + "-";
        AtomicInteger threadCount = new AtomicInteger();
        return runnable -> {
            Thread thread = new Thread(runnable, prefix + threadCount.incrementAndGet());
            // Daemon: a worker left behind by an abrupt exit can never keep the JVM alive.
            thread.setDaemon(true);
            return thread;
        };
    }

    private record Completion(String taskId, TaskState state, Throwable error) {
    }
}
