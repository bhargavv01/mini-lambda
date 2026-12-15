package com.minilambda.function;

/** Becomes a 409 response, see ApiExceptionHandler. */
public class FunctionAlreadyExistsException extends RuntimeException {

    public FunctionAlreadyExistsException(String name) {
        super("Function '" + name + "' already exists");
    }
}
