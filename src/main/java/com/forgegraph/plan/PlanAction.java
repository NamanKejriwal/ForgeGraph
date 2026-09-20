package com.forgegraph.plan;

/** What the build will do with a target. */
public enum PlanAction {

    /** The target must be compiled. */
    BUILD,

    /** The previous build can be reused as is. */
    SKIP
}
