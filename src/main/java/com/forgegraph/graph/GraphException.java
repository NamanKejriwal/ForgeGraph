package com.forgegraph.graph;

import java.util.List;

/** Thrown for an invalid graph: an unknown target, or a cyclic dependency. */
public final class GraphException extends RuntimeException {

    private final List<String> cyclePath;

    public GraphException(String message) {
        super(message);
        this.cyclePath = List.of();
    }

    /** @param cyclePath the offending cycle, first and last element equal, e.g. {@code [a, b, c, a]} */
    public GraphException(String message, List<String> cyclePath) {
        super(message);
        this.cyclePath = List.copyOf(cyclePath);
    }

    /** The cycle that caused this exception, or an empty list if it was not a cycle error. */
    public List<String> cyclePath() {
        return cyclePath;
    }
}
