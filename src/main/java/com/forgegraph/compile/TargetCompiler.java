package com.forgegraph.compile;

/** Compiles the sources of one target. Exists so that tests can substitute a fake for the real {@code javac}. */
public interface TargetCompiler {

    /**
     * Compiles {@code request}, writing class files below its output directory.
     *
     * @return the outcome; compile errors and a missing compiler are results, not exceptions
     */
    CompileResult compile(CompileRequest request);
}
