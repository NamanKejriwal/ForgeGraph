package com.forgegraph.engine;

/**
 * What {@code clean} removed.
 *
 * @param removed      whether there was anything to remove
 * @param filesRemoved how many files were deleted
 */
public record CleanResult(boolean removed, int filesRemoved) {
}
