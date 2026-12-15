package com.minilambda.function;

import java.time.Instant;

/**
 * The JSON we return. Kept separate from the entity so that internal columns
 * (id, codeId) stay private and the table can change without breaking API clients.
 */
public record FunctionResponse(String name, String handler, int memoryMb, int timeoutMs, Instant createdAt) {

    static FunctionResponse from(FunctionEntity function) {
        return new FunctionResponse(
                function.getName(),
                function.getHandler(),
                function.getMemoryMb(),
                function.getTimeoutMs(),
                function.getCreatedAt());
    }
}
