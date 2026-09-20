/**
 * Incremental planner: turns current fingerprints and cache lookups into a BUILD/SKIP plan
 * with a reason per target. A pure function with no I/O.
 *
 * <p>Depends on: {@code graph} and {@code cache.CacheLookup} values only.
 */
package com.forgegraph.plan;
