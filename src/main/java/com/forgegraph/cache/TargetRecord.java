package com.forgegraph.cache;

import java.util.Objects;

/**
 * What ForgeGraph remembers about one successfully built target (spec section 8.2).
 *
 * @param name         target name
 * @param fingerprint  SHA-256 fingerprint the target was built with
 * @param artifactPath the artifact directory, relative to the cache directory and {@code /}-separated
 * @param lastStatus   status of the recorded build
 */
public record TargetRecord(String name, String fingerprint, String artifactPath, Status lastStatus) {

    /**
     * Only successful builds are ever persisted (spec section 10), so {@code SUCCESS} is the only status.
     * A failed build leaves no record, and a state file claiming any other status is rejected as corrupt.
     */
    public enum Status { SUCCESS }

    public TargetRecord {
        requireText(name, "name");
        requireText(fingerprint, "fingerprint");
        requireText(artifactPath, "artifactPath");
        Objects.requireNonNull(lastStatus, "lastStatus");
    }

    private static void requireText(String value, String field) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(field + " must be a non-empty string");
        }
    }
}
