package com.minilambda.invocation;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.minilambda.MiniLambdaProperties;
import com.minilambda.container.AgentConnection;
import com.minilambda.container.ContainerCrashedException;
import com.minilambda.container.ContainerRuntime;
import com.minilambda.container.ContainerTimeoutException;
import com.minilambda.function.CodeStorage;
import com.minilambda.function.FunctionEntity;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.time.Duration;

/**
 * Runs a function once, in a new container that is removed afterwards. Every invocation is
 * therefore a cold start. The container pool of milestone 3 will change that.
 */
@Component
public class FunctionRunner {

    private static final Logger log = LoggerFactory.getLogger(FunctionRunner.class);

    private final ContainerRuntime runtime;
    private final CodeStorage codeStorage;
    private final ObjectMapper objectMapper; // Spring Boot's JSON converter
    private final Duration startTimeout;

    public FunctionRunner(ContainerRuntime runtime, CodeStorage codeStorage, ObjectMapper objectMapper,
                          MiniLambdaProperties properties) {
        this.runtime = runtime;
        this.codeStorage = codeStorage;
        this.objectMapper = objectMapper;
        this.startTimeout = properties.container().startTimeout();
    }

    /** Never throws: whatever goes wrong becomes an outcome, so that it can be recorded. */
    public InvocationOutcome run(FunctionEntity function, String event) {
        String containerId;
        try {
            containerId = runtime.start(
                    codeStorage.directoryOf(function.getCodeId()), function.getHandler(), function.getMemoryMb());
        } catch (RuntimeException e) {
            return platformError(function, e);
        }

        try (AgentConnection connection = runtime.connect(containerId)) {
            connection.awaitReady(startTimeout);
            String response = connection.invoke(event, Duration.ofMillis(function.getTimeoutMs()));
            return parse(response);
        } catch (ContainerTimeoutException e) {
            return InvocationOutcome.failure(InvocationStatus.TIMEOUT, e.getMessage());
        } catch (ContainerCrashedException e) {
            return explainCrash(function, containerId, e);
        } catch (RuntimeException e) {
            return platformError(function, e);
        } finally {
            // Runs in every case. After a timeout this is what stops the stuck code.
            runtime.remove(containerId);
        }
    }

    private InvocationOutcome parse(String response) {
        try {
            AgentResponse parsed = objectMapper.readValue(response, AgentResponse.class);
            InvocationStatus status =
                    parsed.error() == null ? InvocationStatus.SUCCESS : InvocationStatus.FUNCTION_ERROR;
            return new InvocationOutcome(status, parsed.result(), parsed.logs(), parsed.error());
        } catch (JsonProcessingException e) {
            throw new ContainerCrashedException("The container sent an invalid response");
        }
    }

    private InvocationOutcome explainCrash(FunctionEntity function, String containerId, ContainerCrashedException e) {
        try {
            if (runtime.ranOutOfMemory(containerId)) {
                return InvocationOutcome.failure(InvocationStatus.OUT_OF_MEMORY,
                        "The function used more than its limit of " + function.getMemoryMb() + " MB");
            }
            return InvocationOutcome.failure(InvocationStatus.CRASHED, e.getMessage());
        } catch (RuntimeException dockerError) {
            return platformError(function, dockerError);
        }
    }

    private InvocationOutcome platformError(FunctionEntity function, RuntimeException e) {
        log.error("Could not run function '{}'", function.getName(), e);
        return InvocationOutcome.failure(InvocationStatus.PLATFORM_ERROR, e.getMessage());
    }
}
