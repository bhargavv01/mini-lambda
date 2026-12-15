package com.minilambda.pool;

/** The function is at its limit and its queue is full. Becomes a 429 response, see ApiExceptionHandler. */
public class TooManyRequestsException extends RuntimeException {

    public TooManyRequestsException(String functionName) {
        super("Function '" + functionName + "' has too many requests waiting. Try again later.");
    }
}
