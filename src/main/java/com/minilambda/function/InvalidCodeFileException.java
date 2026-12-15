package com.minilambda.function;

/** Becomes a 400 response, see ApiExceptionHandler. */
public class InvalidCodeFileException extends RuntimeException {

    public InvalidCodeFileException(String message) {
        super(message);
    }
}
