package com.forgegraph.engine;

import java.util.List;

/**
 * What is currently in the cache directory.
 *
 * @param cacheDirExists whether the cache directory exists at all
 * @param bytes          total size of every file below the cache directory
 * @param files          number of files below the cache directory
 * @param targets        one entry per target recorded in the build state, sorted by name
 */
public record CacheStatus(boolean cacheDirExists, long bytes, int files, List<Target> targets) {

    public CacheStatus {
        targets = List.copyOf(targets);
    }

    /**
     * @param name          target name
     * @param fingerprint   the fingerprint the target was last built with
     * @param lastStatus    status of that build
     * @param artifactValid whether the recorded artifact still exists and is verified as belonging to that build
     */
    public record Target(String name, String fingerprint, String lastStatus, boolean artifactValid) {
    }
}
