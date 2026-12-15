package com.minilambda.invocation;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.minilambda.MiniLambdaProperties;
import com.minilambda.container.ContainerCrashedException;
import com.minilambda.container.ContainerRuntime;
import com.minilambda.container.ContainerTimeoutException;
import com.minilambda.function.CodeStorage;
import com.minilambda.function.FunctionEntity;
import com.minilambda.pool.ContainerState;
import com.minilambda.pool.FunctionPool;
import com.minilambda.pool.PoolManager;
import com.minilambda.pool.PooledContainer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;

/**
 * Runs a function once: gets a container from the pool, starts it if it is new, calls the
 * function, and hands the container back.
 */
@Component
public class FunctionRunner {

    private static final Logger log = LoggerFactory.getLogger(FunctionRunner.class);

    private final PoolManager poolManager;
    private final ContainerRuntime runtime;
    private final CodeStorage codeStorage;
    private final ObjectMapper objectMapper; // Spring Boot's JSON converter
    private final Duration startTimeout;

    public FunctionRunner(PoolManager poolManager, ContainerRuntime runtime, CodeStorage codeStorage,
                          ObjectMapper objectMapper, MiniLambdaProperties properties) {
        this.poolManager = poolManager;
        this.runtime = runtime;
        this.codeStorage = codeStorage;
        this.objectMapper = objectMapper;
        this.startTimeout = properties.container().startTimeout();
    }

    /**
     * Throws only if the function never got a container (queue full, or function deleted).
     * After that, whatever goes wrong becomes an outcome, so that it can be recorded.
     */
    public CompletedRun run(FunctionEntity function, String event) {
        FunctionPool pool = poolManager.poolOf(function);
        PooledContainer container = pool.acquire();

        // From here on we own the container and must hand it back. Only a container that has
        // answered properly may be used again, so assume the worst until then.
        boolean reusable = false;
        try {
            Instant startedAt = Instant.now().truncatedTo(ChronoUnit.MICROS);
            // nanoTime is for measuring durations. The wall clock can jump when it is synchronised.
            long start = System.nanoTime();
            boolean coldStart = container.state() == ContainerState.STARTING;

            InvocationOutcome outcome;
            try {
                if (coldStart) {
                    container.start(runtime, codeStorage.directoryOf(function.getCodeId()), function, startTimeout);
                }
                AgentResponse response = parse(
                        container.connection().invoke(event, Duration.ofMillis(function.getTimeoutMs())));
                // An exception in the handler is fine, the next call may work. But if
                // the import failed, every call would fail, so let the next one try a new container.
                reusable = response.loaded();
                outcome = toOutcome(response);
            } catch (ContainerTimeoutException e) {
                outcome = InvocationOutcome.failure(InvocationStatus.TIMEOUT, e.getMessage());
            } catch (ContainerCrashedException e) {
                outcome = explainCrash(function, container, e);
            } catch (RuntimeException e) {
                outcome = platformError(function, e);
            }
            long durationMs = Duration.ofNanos(System.nanoTime() - start).toMillis();
            return new CompletedRun(startedAt, durationMs, coldStart, outcome);
        } finally {
            if (reusable) {
                pool.release(container);
            } else {
                pool.discard(container); // after a timeout, this is what stops the stuck code
            }
        }
    }

    private AgentResponse parse(String response) {
        try {
            return objectMapper.readValue(response, AgentResponse.class);
        } catch (JsonProcessingException e) {
            throw new ContainerCrashedException("The container sent an invalid response");
        }
    }

    private static InvocationOutcome toOutcome(AgentResponse response) {
        InvocationStatus status =
                response.error() == null ? InvocationStatus.SUCCESS : InvocationStatus.FUNCTION_ERROR;
        return new InvocationOutcome(status, response.result(), response.logs(), response.error());
    }

    private InvocationOutcome explainCrash(FunctionEntity function, PooledContainer container,
                                           ContainerCrashedException e) {
        try {
            if (runtime.ranOutOfMemory(container.id())) {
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
