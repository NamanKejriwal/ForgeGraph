package com.forgegraph.config;

import java.util.List;

/**
 * A validated build configuration.
 *
 * @param targets all targets in declared order
 */
public record BuildConfig(List<TargetConfig> targets) {

    public BuildConfig {
        targets = List.copyOf(targets);
    }
}
