package com.minilambda.pool;

import com.minilambda.container.FakeContainerRuntime;
import com.minilambda.function.FunctionEntity;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** The state machine on its own. */
class PooledContainerTest {

    private final FakeContainerRuntime runtime = new FakeContainerRuntime();

    @Test
    void goesThroughItsLife() {
        PooledContainer container = new PooledContainer();
        assertThat(container.state()).isEqualTo(ContainerState.STARTING);
        assertThat(container.tryClaim()).isFalse();

        start(container);
        assertThat(container.state()).isEqualTo(ContainerState.BUSY);
        assertThat(container.tryClaim()).isFalse();
        assertThat(container.tryStop()).as("a busy container cannot be reaped").isFalse();

        container.makeIdle();
        assertThat(container.tryClaim()).isTrue();

        container.makeIdle();
        assertThat(container.tryStop()).isTrue();
        assertThat(container.tryClaim()).isFalse();
    }

    @Test
    void stoppingIsFinal() {
        PooledContainer container = idleContainer();
        container.tryStop();

        assertThatThrownBy(container::makeIdle).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(container::stopByOwner).isInstanceOf(IllegalStateException.class);
    }

    /** Half of the threads are requests and half are reapers, and all want the same idle container. */
    @Test
    void onlyOneThreadGetsAnIdleContainer() throws Exception {
        int threads = 16;
        try (ExecutorService executor = Executors.newFixedThreadPool(threads)) {
            for (int round = 0; round < 2000; round++) {
                PooledContainer container = idleContainer();
                CyclicBarrier start = new CyclicBarrier(threads); // lets all threads go at the same moment
                List<Callable<Boolean>> attempts = new ArrayList<>();
                for (int i = 0; i < threads; i++) {
                    boolean isRequest = i % 2 == 0;
                    attempts.add(() -> {
                        start.await();
                        return isRequest ? container.tryClaim() : container.tryStop();
                    });
                }
                int winners = 0;
                for (Future<Boolean> attempt : executor.invokeAll(attempts)) {
                    winners += attempt.get() ? 1 : 0;
                }
                assertThat(winners).isEqualTo(1);
            }
        }
    }

    private PooledContainer idleContainer() {
        PooledContainer container = new PooledContainer();
        start(container);
        container.makeIdle();
        return container;
    }

    private void start(PooledContainer container) {
        container.start(runtime, Path.of("code"),
                new FunctionEntity("f", "handler", 128, 1000, UUID.randomUUID()), Duration.ofSeconds(1));
    }
}
