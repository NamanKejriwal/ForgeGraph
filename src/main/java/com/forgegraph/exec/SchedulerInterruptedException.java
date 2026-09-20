package com.forgegraph.exec;

/**
 * Thrown when the thread that called the scheduler is interrupted while work is still in flight. The worker
 * threads have been asked to stop, but tasks already running may or may not have finished; only the tasks that
 * did finish successfully have had their results recorded.
 */
public final class SchedulerInterruptedException extends RuntimeException {

    private final transient ExecutionReport partialReport;

    SchedulerInterruptedException(String message, ExecutionReport partialReport) {
        super(message);
        this.partialReport = partialReport;
    }

    /** What had been decided when the interruption arrived. Tasks still in flight are reported as BLOCKED. */
    public ExecutionReport partialReport() {
        return partialReport;
    }
}
