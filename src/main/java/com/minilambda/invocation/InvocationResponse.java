package com.minilambda.invocation;

import java.time.Instant;

/** One entry of the history, as JSON. */
public record InvocationResponse(Long id, Instant startedAt, long durationMs, boolean coldStart,
                                 InvocationStatus status, String error, String logs) {

    static InvocationResponse from(InvocationEntity invocation) {
        return new InvocationResponse(
                invocation.getId(),
                invocation.getStartedAt(),
                invocation.getDurationMs(),
                invocation.isColdStart(),
                invocation.getStatus(),
                invocation.getError(),
                invocation.getLogs());
    }
}
