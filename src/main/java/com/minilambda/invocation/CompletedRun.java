package com.minilambda.invocation;

import java.time.Instant;

/**
 * An outcome together with how it came about.
 *
 * @param startedAt  when the request got its container, after any waiting in the queue
 * @param durationMs from then until the outcome was known. Includes starting the container if it was a
 *                   cold start, but neither waiting in the queue nor cleaning up.
 */
public record CompletedRun(Instant startedAt, long durationMs, boolean coldStart, InvocationOutcome outcome) {
}
