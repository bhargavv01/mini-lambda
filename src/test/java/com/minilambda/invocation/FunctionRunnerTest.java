package com.minilambda.invocation;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.minilambda.MiniLambdaProperties;
import com.minilambda.container.AgentConnection;
import com.minilambda.container.ContainerCrashedException;
import com.minilambda.container.ContainerRuntime;
import com.minilambda.container.ContainerTimeoutException;
import com.minilambda.function.CodeStorage;
import com.minilambda.function.FunctionEntity;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.time.Duration;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Uses a fake ContainerRuntime (a Mockito mock), so every failure can be produced on demand and
 * without Docker. Most important: the container is removed in every case.
 */
class FunctionRunnerTest {

    private final ContainerRuntime runtime = mock(ContainerRuntime.class);
    private final AgentConnection connection = mock(AgentConnection.class);
    private final FunctionEntity function = new FunctionEntity("hello", "handler", 128, 1000, UUID.randomUUID());

    private FunctionRunner runner;

    @BeforeEach
    void setUp() {
        MiniLambdaProperties properties = new MiniLambdaProperties(Path.of("code"),
                new MiniLambdaProperties.Container("image", 1, 64, Duration.ofSeconds(5)));
        runner = new FunctionRunner(runtime, new CodeStorage(properties), new ObjectMapper(), properties);
        when(runtime.start(any(), anyString(), anyInt())).thenReturn("c1");
        when(runtime.connect("c1")).thenReturn(connection);
    }

    @Test
    void success() {
        when(connection.invoke(any(), any())).thenReturn("{\"result\": 42, \"logs\": \"hi\", \"error\": null}");

        InvocationOutcome outcome = runner.run(function, "{}");

        assertThat(outcome.status()).isEqualTo(InvocationStatus.SUCCESS);
        assertThat(outcome.result().asInt()).isEqualTo(42);
        assertThat(outcome.logs()).isEqualTo("hi");
        verify(runtime).remove("c1");
    }

    @Test
    void timeoutKillsTheContainer() {
        when(connection.invoke(any(), any())).thenThrow(new ContainerTimeoutException("too slow"));

        assertThat(runner.run(function, "{}").status()).isEqualTo(InvocationStatus.TIMEOUT);
        verify(runtime).remove("c1");
    }

    @Test
    void crashIsReportedAsOutOfMemoryOnlyWhenDockerSaysSo() {
        when(connection.invoke(any(), any())).thenThrow(new ContainerCrashedException("gone"));

        when(runtime.ranOutOfMemory("c1")).thenReturn(true);
        assertThat(runner.run(function, "{}").status()).isEqualTo(InvocationStatus.OUT_OF_MEMORY);

        when(runtime.ranOutOfMemory("c1")).thenReturn(false);
        assertThat(runner.run(function, "{}").status()).isEqualTo(InvocationStatus.CRASHED);
    }

    @Test
    void invalidResponseCountsAsACrash() {
        when(connection.invoke(any(), any())).thenReturn("not json");

        assertThat(runner.run(function, "{}").status()).isEqualTo(InvocationStatus.CRASHED);
        verify(runtime).remove("c1");
    }

    @Test
    void dockerProblemsArePlatformErrors() {
        doThrow(new IllegalStateException("no Docker")).when(runtime).start(any(), anyString(), anyInt());

        assertThat(runner.run(function, "{}").status()).isEqualTo(InvocationStatus.PLATFORM_ERROR);
        verify(runtime, never()).remove(any());
    }
}
