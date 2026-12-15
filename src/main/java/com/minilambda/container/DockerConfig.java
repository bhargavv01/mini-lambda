package com.minilambda.container;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.core.DefaultDockerClientConfig;
import com.github.dockerjava.core.DockerClientConfig;
import com.github.dockerjava.core.DockerClientImpl;
import com.github.dockerjava.httpclient5.ApacheDockerHttpClient;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Creates the Docker client. We cannot put {@code @Component} on a class from a library, so a
 * {@code @Bean} method builds the object and Spring manages it from there. Spring also calls
 * its {@code close()} method when the application stops.
 */
@Configuration
public class DockerConfig {

    @Bean
    DockerClient dockerClient() {
        // Finds Docker by itself: the DOCKER_HOST variable, the active Docker context, or the default
        // (a Unix socket on Linux, a named pipe on Windows).
        DockerClientConfig config = DefaultDockerClientConfig.createDefaultConfigBuilder().build();
        ApacheDockerHttpClient httpClient = new ApacheDockerHttpClient.Builder()
                .dockerHost(config.getDockerHost())
                .sslConfig(config.getSSLConfig())
                .build();
        return DockerClientImpl.getInstance(config, httpClient);
    }
}
