package com.minilambda.function;

/** Becomes a 404 response, see ApiExceptionHandler. */
public class FunctionNotFoundException extends RuntimeException {

    public FunctionNotFoundException(String name) {
        super("Function '" + name + "' does not exist");
    }
}
