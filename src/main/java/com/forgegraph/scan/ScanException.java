package com.forgegraph.scan;

/**
 * Thrown when a target's source directories cannot be scanned, e.g. a directory does not exist.
 * This is a planning error that aborts the build before any task runs, not a task failure.
 */
public final class ScanException extends RuntimeException {

    public ScanException(String message) {
        super(message);
    }

    public ScanException(String message, Throwable cause) {
        super(message, cause);
    }
}
