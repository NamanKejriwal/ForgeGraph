package com.forgegraph.config;

import java.util.List;
import java.util.Objects;

/**
 * One build target as declared in {@code build.json}.
 *
 * @param name         unique target name
 * @param sourceDirs   source directories, relative to the project root
 * @param dependencies names of the targets this target directly depends on, in declared order
 * @param compilerFlags flags passed to {@code javac}, in declared order
 */
public record TargetConfig(
        String name,
        List<String> sourceDirs,
        List<String> dependencies,
        List<String> compilerFlags) {

    public TargetConfig {
        Objects.requireNonNull(name, "name");
        sourceDirs = List.copyOf(sourceDirs);
        dependencies = List.copyOf(dependencies);
        compilerFlags = List.copyOf(compilerFlags);
    }
}
