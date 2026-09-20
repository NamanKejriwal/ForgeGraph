/**
 * Task model and dependency-aware scheduler: bounded {@code ExecutorService}, {@code AtomicInteger}
 * in-degree tracking, and failure propagation.
 *
 * <p>Depends on: nothing else in ForgeGraph. Runs opaque task actions and knows nothing about
 * javac, fingerprints or the cache.
 */
package com.forgegraph.exec;
