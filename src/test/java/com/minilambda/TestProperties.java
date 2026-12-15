package com.minilambda;

import java.nio.file.Path;
import java.time.Duration;

/** Settings for unit tests that run without Spring. */
public class TestProperties {

    public static MiniLambdaProperties with(Path codeDir, int maxConcurrency, int queueSize) {
        return new MiniLambdaProperties(codeDir,
                new MiniLambdaProperties.Container("image", 1, 64, Duration.ofSeconds(5), "test"),
                new MiniLambdaProperties.Pool(maxConcurrency, queueSize, Duration.ofMinutes(1), Duration.ofSeconds(5)));
    }
}
