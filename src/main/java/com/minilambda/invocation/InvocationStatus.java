package com.minilambda.invocation;

/** How an invocation ended. Stored by name in the database, so do not rename these. */
public enum InvocationStatus {
    SUCCESS,
    /** The user's code raised an exception, or could not be imported. */
    FUNCTION_ERROR,
    TIMEOUT,
    OUT_OF_MEMORY,
    /** The container stopped for another reason, for example os._exit(). */
    CRASHED,
    /** Our fault rather than the function's, for example when Docker is not running. */
    PLATFORM_ERROR
}
