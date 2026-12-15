package com.minilambda;

import jakarta.validation.constraints.NotNull;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

import java.nio.file.Path;

/**
 * Our own settings: everything under {@code mini-lambda:} in application.yml.
 * Spring converts {@code code-dir} to {@code codeDir}. {@code @Validated} makes a missing
 * value stop the application at startup rather than fail on the first upload.
 */
@Validated
@ConfigurationProperties("mini-lambda")
public record MiniLambdaProperties(@NotNull Path codeDir) {
}
