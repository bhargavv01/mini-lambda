package com.minilambda.invocation;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.minilambda.MiniLambdaProperties;
import com.minilambda.TestProperties;
import com.minilambda.container.AgentConnection;
import com.minilambda.container.ContainerCrashedException;
import com.minilambda.container.ContainerRuntime;
import com.minilambda.container.ContainerTimeoutException;
import com.minilambda.function.CodeStorage;
import com.minilambda.function.FunctionEntity;
import com.minilambda.pool.PoolManager;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.file.Path;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Uses a fake ContainerRuntime (a Mockito mock), so every failure can be produced on demand and
 * without Docker. Most important: only a healthy container stays in the pool.
 */
@Timeout(10) // a container that is not handed back would make the next run wait forever
class FunctionRunnerTest {

    private final ContainerRuntime runtime = mock(ContainerRuntime.class);
    private final AgentConnection connection = mock(AgentConnection.class);
    private final FunctionEntity function = new FunctionEntity("hello", "handler", 128, 1000, UUID.randomUUID());

    private FunctionRunner runner;

    @BeforeEach
    void setUp() {
        ReflectionTestUtils.setField(function, "id", 1L); // normally set by the database
        MiniLambdaProperties properties = TestProperties.with(Path.of("code"), 1, 0);
        when(connection.isOpen()).thenReturn(true);
        runner = new FunctionRunner(new PoolManager(runtime, properties), runtime, new CodeStorage(properties), new ObjectMapper(), properties);
        when(runtime.start(any(), anyString(), anyInt())).thenReturn("c1");
        when(runtime.connect("c1")).thenReturn(connection);
    }

    @Test
    void success() {
        when(connection.invoke(any(), any())).thenReturn("{\"result\": 42, \"logs\": \"hi\", \"error\": null, \"loaded\": true}");

        InvocationOutcome outcome = runner.run(function, "{}").outcome();

        assertThat(outcome.status()).isEqualTo(InvocationStatus.SUCCESS);
        assertThat(outcome.result().asInt()).isEqualTo(42);
        assertThat(outcome.logs()).isEqualTo("hi");
    }

    @Test
    void onlyTheFirstRunIsAColdStart() {
        when(connection.invoke(any(), any())).thenReturn(
                "{\"result\": 1, \"logs\": \"\", \"error\": null, \"loaded\": true}");

        assertThat(runner.run(function, "{}").coldStart()).isTrue();
        assertThat(runner.run(function, "{}").coldStart()).isFalse();
        verify(runtime, times(1)).start(any(), anyString(), anyInt());
    }

    @Test
    void keepsTheContainerAfterAnExceptionInTheHandler() {
        when(connection.invoke(any(), any())).thenReturn(
                "{\"result\": null, \"logs\": \"\", \"error\": \"ValueError\", \"loaded\": true}");

        assertThat(runner.run(function, "{}").outcome().status()).isEqualTo(InvocationStatus.FUNCTION_ERROR);
        verify(runtime, never()).remove(any());
    }

    @Test
    void removesTheContainerIfTheCodeCouldNotBeLoaded() {
        when(connection.invoke(any(), any())).thenReturn(
                "{\"result\": null, \"logs\": \"\", \"error\": \"SyntaxError\", \"loaded\": false}");

        assertThat(runner.run(function, "{}").outcome().status()).isEqualTo(InvocationStatus.FUNCTION_ERROR);
        verify(runtime).remove("c1");
    }

    @Test
    void timeoutKillsTheContainer() {
        when(connection.invoke(any(), any())).thenThrow(new ContainerTimeoutException("too slow"));

        assertThat(runner.run(function, "{}").outcome().status()).isEqualTo(InvocationStatus.TIMEOUT);
        verify(runtime).remove("c1");
    }

    @Test
    void crashIsReportedAsOutOfMemoryOnlyWhenDockerSaysSo() {
        when(connection.invoke(any(), any())).thenThrow(new ContainerCrashedException("gone"));

        when(runtime.ranOutOfMemory("c1")).thenReturn(true);
        assertThat(runner.run(function, "{}").outcome().status()).isEqualTo(InvocationStatus.OUT_OF_MEMORY);

        when(runtime.ranOutOfMemory("c1")).thenReturn(false);
        assertThat(runner.run(function, "{}").outcome().status()).isEqualTo(InvocationStatus.CRASHED);
    }

    @Test
    void invalidResponseCountsAsACrash() {
        when(connection.invoke(any(), any())).thenReturn("not json");

        assertThat(runner.run(function, "{}").outcome().status()).isEqualTo(InvocationStatus.CRASHED);
        verify(runtime).remove("c1");
    }

    @Test
    void dockerProblemsArePlatformErrors() {
        doThrow(new IllegalStateException("no Docker")).when(runtime).start(any(), anyString(), anyInt());

        assertThat(runner.run(function, "{}").outcome().status()).isEqualTo(InvocationStatus.PLATFORM_ERROR);
        verify(runtime, never()).remove(any());
    }
}
