/**
 * Renders plan decisions and run outcomes as human-readable explanations
 * (REBUILT / SKIPPED / BLOCKED / FAILED).
 *
 * <p>Depends on: {@code plan} decisions and {@code exec.TaskState} only. Formatting only: it explains what the
 * planner decided and what happened, and never plans or executes anything. It knows nothing about the engine,
 * javac or the cache; the engine describes each target's fate in a {@code TargetReport}.
 */
package com.forgegraph.explain;
