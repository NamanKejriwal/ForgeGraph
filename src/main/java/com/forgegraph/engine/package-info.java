/**
 * The only place that wires the other subsystems together: config, graph, scan, fingerprint, plan,
 * cache, compile, exec and explain.
 *
 * <p>So far it contains {@code TargetBuilder}, the single-target build step (stage, compile, promote or
 * discard, record), with its {@code BuildTask} input and {@code BuildResult} output. The
 * {@code BuildEngine} facade that runs a whole build is not written yet.
 *
 * <p>Depends on: all other packages. Only {@code cli} depends on this package.
 */
package com.forgegraph.engine;
