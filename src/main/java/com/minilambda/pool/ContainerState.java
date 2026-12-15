package com.minilambda.pool;

/**
 * <pre>
 *   STARTING --> BUSY <--> IDLE
 *       |          |         |
 *       +----------+---------+--> STOPPING
 * </pre>
 * A container starts because a request needs it, so it goes straight from STARTING to BUSY.
 * STOPPING is final.
 */
public enum ContainerState {
    /** Being started by the request that will use it first. */
    STARTING,
    /** Waiting for work. The only state in which a request or the reaper may take it. */
    IDLE,
    /** Used by exactly one request. */
    BUSY,
    /** Being removed. */
    STOPPING
}
