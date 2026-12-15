package com.minilambda.container;

/** The container stopped, or broke the protocol, before it answered. */
public class ContainerCrashedException extends RuntimeException {

    public ContainerCrashedException(String message) {
        super(message);
    }
}
