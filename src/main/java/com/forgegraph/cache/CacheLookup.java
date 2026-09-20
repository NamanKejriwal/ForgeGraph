package com.forgegraph.cache;

/** Outcome of checking whether a target's previous build can be reused. Only {@link #HIT} allows reuse. */
public enum CacheLookup {

    /** The stored fingerprint equals the requested one and the artifact exists and carries that fingerprint. */
    HIT,

    /** Nothing is recorded for the target: first build, unreadable or corrupt state, or a target never built. */
    NO_ENTRY,

    /** The target was built before, but with a different fingerprint, so its inputs have changed. */
    FINGERPRINT_MISMATCH,

    /** The fingerprint matches, but the artifact is missing, incomplete, or cannot be verified as that build. */
    ARTIFACT_MISSING
}
