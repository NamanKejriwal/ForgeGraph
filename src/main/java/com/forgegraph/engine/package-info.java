/**
 * {@code BuildEngine} facade: the only place that wires config, graph, scan, fingerprint,
 * plan, cache, compile, exec and explain together.
 *
 * <p>Depends on: all other packages. Only {@code cli} depends on this package.
 */
package com.forgegraph.engine;
