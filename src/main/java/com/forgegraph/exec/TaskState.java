package com.forgegraph.exec;

/**
 * The execution state of one task.
 *
 * <p>Specification section 7.1 lists PENDING, RUNNING, SUCCESS, FAILED and SKIPPED. {@link #BLOCKED} is added
 * because section 7.4 and section 9.1 require "blocked by an upstream failure" to be distinguishable from
 * "skipped because the cache was still valid"; keeping both meanings in SKIPPED would lose that distinction.
 */
public enum TaskState {

    /** Not started: either waiting for dependencies, or never reached. */
    PENDING,

    /**
     * Handed to a worker thread and running now. {@link Scheduler} does not record this state: nothing observes
     * a task while it is in flight, and storing it would mean sharing mutable state with the workers for a value
     * no one reads. It is named here because it is part of a task's life cycle (specification section 7.1).
     */
    RUNNING,

    /** Finished successfully. */
    SUCCESS,

    /** The task itself failed, or threw. */
    FAILED,

    /** Never run, because a dependency failed or was itself blocked. */
    BLOCKED,

    /** Never offered to the scheduler, because no work was needed (a cache hit). */
    SKIPPED;

    /** True once the state can no longer change. */
    public boolean isTerminal() {
        return this != PENDING && this != RUNNING;
    }
}
