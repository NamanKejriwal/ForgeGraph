package com.forgegraph.exec;

/**
 * The work the scheduler runs for one task. Called on a worker thread, once per task at most, and only after
 * every dependency of that task has succeeded.
 *
 * <p>The scheduler knows nothing about what the work is: compiling, or a test double. Implementations must be
 * safe to call concurrently for different task ids.
 */
@FunctionalInterface
public interface TaskAction {

    /**
     * @param taskId the task to run
     * @return whether the work succeeded; returning {@code false} and throwing are both treated as a failure,
     *         and either way every dependent of this task is blocked
     */
    boolean run(String taskId);
}
