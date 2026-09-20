/**
 * Task model and dependency-aware scheduler: bounded {@code ExecutorService}, {@code AtomicInteger}
 * in-degree tracking, and failure propagation.
 *
 * <p>Depends on: nothing else in ForgeGraph. The scheduler runs opaque {@code TaskAction}s over task names and
 * knows nothing about javac, fingerprints or the cache, so it can be tested on its own with mock tasks. Turning
 * a build plan into tasks is {@code engine}'s job.
 */
package com.forgegraph.exec;
