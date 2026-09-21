package com.forgegraph.engine;

/**
 * Thrown when a build cannot even be planned because of how the project is laid out on disk, for example a
 * source directory that does not exist. Aborts before any task runs; it is not a task failure.
 */
public final class PlanningException extends RuntimeException {

    public PlanningException(String message) {
        super(message);
    }
}
