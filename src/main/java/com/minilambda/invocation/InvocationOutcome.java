package com.minilambda.invocation;

import com.fasterxml.jackson.databind.JsonNode;

/**
 * What came out of running a function once.
 *
 * @param result what the handler returned, only for SUCCESS
 * @param logs   what the function printed. Null if the container was lost, because the logs
 *               are part of the response that never came.
 * @param error  what went wrong, null for SUCCESS
 */
public record InvocationOutcome(InvocationStatus status, JsonNode result, String logs, String error) {

    static InvocationOutcome failure(InvocationStatus status, String error) {
        return new InvocationOutcome(status, null, null, error);
    }
}
