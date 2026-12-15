package com.minilambda.container;

/** The container did not answer in time. It may be stuck, so it must not be used again. */
public class ContainerTimeoutException extends RuntimeException {

    public ContainerTimeoutException(String message) {
        super(message);
    }
}
