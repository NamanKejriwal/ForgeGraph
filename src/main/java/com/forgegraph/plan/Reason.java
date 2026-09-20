package com.forgegraph.plan;

/**
 * Why a target got its {@link PlanAction}. Exactly one reason is reported per target; see
 * {@link IncrementalPlanner} for which reason wins when several apply.
 */
public enum Reason {

    /** SKIP: the fingerprint is unchanged and the artifact is intact (spec 9.1, "Fingerprint unchanged"). */
    CACHE_HIT,

    /** BUILD: nothing usable is recorded for the target, e.g. a first build or unreadable state. */
    NO_PREVIOUS_BUILD,

    /** BUILD: the target was built before, but its own inputs now give a different fingerprint. */
    FINGERPRINT_CHANGED,

    /** BUILD: the recorded fingerprint matches, but the artifact is missing or cannot be verified. */
    ARTIFACT_MISSING,

    /**
     * BUILD: at least one direct dependency is being rebuilt, so this target is rebuilt too
     * (spec 9.1, "Dependency [X] changed"). {@link Decision#causes()} names those dependencies.
     */
    DEPENDENCY_REBUILT
}
