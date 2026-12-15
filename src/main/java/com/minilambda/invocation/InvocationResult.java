package com.minilambda.invocation;

/**
 * @param invocationId id in the history, or null if the function was deleted while it ran
 */
public record InvocationResult(Long invocationId, boolean coldStart, InvocationOutcome outcome) {
}
