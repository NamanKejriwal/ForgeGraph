/**
 * The only place that wires the other subsystems together: config, graph, scan, fingerprint, plan,
 * cache, compile, exec and explain.
 *
 * <p>{@code BuildEngine} is the facade, one method per command (init, run, plan for explain, affected,
 * status, clean). Underneath it are {@code TargetBuilder}, the single-target build step (stage, compile,
 * promote or discard, record), and {@code PlanExecutor}, which hands a plan's BUILD targets to the scheduler.
 * The engine adds no planning, scheduling, cache or compiler logic of its own.
 *
 * <p>Depends on: all other packages. Only {@code cli} depends on this package.
 */
package com.forgegraph.engine;
