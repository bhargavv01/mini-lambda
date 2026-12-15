package com.minilambda;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

import java.nio.file.Path;
import java.time.Duration;

/**
 * Our own settings: everything under {@code mini-lambda:} in application.yml.
 * Spring converts {@code code-dir} to {@code codeDir}. {@code @Validated} makes a missing
 * value stop the application at startup rather than fail on the first upload.
 */
@Validated
@ConfigurationProperties("mini-lambda")
public record MiniLambdaProperties(@NotNull Path codeDir, @NotNull @Valid Container container) {

    /**
     * @param image        image that function containers are started from
     * @param cpus         how many CPU cores one container may use
     * @param pidsLimit    how many processes and threads one container may have
     * @param startTimeout time a container gets to start and import the user's code
     */
    public record Container(
            @NotBlank String image,
            @Positive double cpus,
            @Positive long pidsLimit,
            @NotNull Duration startTimeout) {
    }
}
