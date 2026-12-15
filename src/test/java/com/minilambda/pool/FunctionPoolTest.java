package com.minilambda.pool;

import com.minilambda.TestProperties;
import com.minilambda.container.FakeContainerRuntime;
import com.minilambda.function.FunctionEntity;
import com.minilambda.function.FunctionNotFoundException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@Timeout(30) // a lost permit would show as waiting forever
class FunctionPoolTest {

    private static final FunctionEntity FUNCTION = new FunctionEntity("f", "handler", 128, 1000, UUID.randomUUID());

    private final FakeContainerRuntime runtime = new FakeContainerRuntime();

    @Test
    void reusesAnIdleContainer() {
        FunctionPool pool = pool(2, 0);

        PooledContainer first = acquireAndStart(pool);
        pool.release(first);
        PooledContainer second = pool.acquire();

        assertThat(second).isSameAs(first);
        assertThat(second.state()).isEqualTo(ContainerState.BUSY);
        assertThat(runtime.started).hasValue(1);
    }

    @Test
    void neverReusesADiscardedContainer() {
        FunctionPool pool = pool(1, 0);

        pool.discard(acquireAndStart(pool));

        assertThat(runtime.alive).isEmpty();
        assertThat(pool.acquire().state()).isEqualTo(ContainerState.STARTING);
    }

    @Test
    void aContainerThatNeverStartedCanBeDiscarded() {
        FunctionPool pool = pool(1, 0);

        pool.discard(pool.acquire());

        assertThat(pool.containerCount()).isZero();
    }

    @Test
    void replacesAContainerThatDiedWhileIdle() {
        FunctionPool pool = pool(1, 0);
        PooledContainer first = acquireAndStart(pool);
        pool.release(first);

        runtime.crash(first.id());
        PooledContainer second = acquireAndStart(pool);

        assertThat(second.id()).isNotEqualTo(first.id());
        assertThat(runtime.alive).containsExactly(second.id());
    }

    @Test
    void rejectsRequestsWhenTheQueueIsFull() throws Exception {
        FunctionPool pool = pool(1, 1);
        PooledContainer container = acquireAndStart(pool);

        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            Future<PooledContainer> waiting = executor.submit(pool::acquire);
            Thread.sleep(200); // until it is in the queue
            assertThat(waiting).isNotDone();

            assertThatThrownBy(pool::acquire).isInstanceOf(TooManyRequestsException.class);

            pool.release(container);
            assertThat(waiting.get()).isSameAs(container); // the waiting request got it
        }
    }

    @Test
    void stopsOnlyContainersThatHaveBeenIdleLongEnough() {
        FunctionPool pool = pool(2, 0);
        PooledContainer busy = acquireAndStart(pool);
        PooledContainer idle = acquireAndStart(pool);
        pool.release(idle);

        pool.stopIdle(Duration.ofMinutes(1));
        assertThat(runtime.alive).containsExactlyInAnyOrder(busy.id(), idle.id());

        pool.stopIdle(Duration.ZERO);
        assertThat(runtime.alive).containsExactly(busy.id());
    }

    @Test
    void closingStopsIdleContainersAtOnceAndBusyOnesWhenTheyFinish() throws Exception {
        FunctionPool pool = pool(2, 5);
        PooledContainer busy = acquireAndStart(pool);
        PooledContainer other = acquireAndStart(pool);

        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            Future<PooledContainer> waiting = executor.submit(pool::acquire);
            Thread.sleep(200);
            pool.release(other); // goes to the waiting request
            pool.release(waiting.get());

            pool.close();
            assertThat(runtime.alive).containsExactly(busy.id());

            pool.release(busy);
            assertThat(runtime.alive).isEmpty();
            assertThatThrownBy(pool::acquire).isInstanceOf(FunctionNotFoundException.class);
        }
    }

    /**
     * Everything at once: 50 requests at a time, some of which break their container, and a
     * reaper that tries to stop every idle container all the time.
     */
    @Test
    void survivesManyRequestsAndAnAggressiveReaper() throws Exception {
        int limit = 5;
        FunctionPool pool = pool(limit, 45);
        Set<PooledContainer> inUse = ConcurrentHashMap.newKeySet();
        AtomicBoolean finished = new AtomicBoolean();

        // Real operating system threads, so that the threads truly interrupt each other.
        try (ExecutorService executor = Executors.newFixedThreadPool(51)) {
            Future<?> reaper = executor.submit(() -> {
                while (!finished.get()) {
                    pool.stopIdle(Duration.ZERO);
                }
            });
            List<Future<?>> requests = new ArrayList<>();
            for (int i = 0; i < 50; i++) {
                requests.add(executor.submit(() -> {
                    for (int round = 0; round < 1000; round++) {
                        PooledContainer container = acquireAndStart(pool);
                        assertThat(inUse.add(container)).as("nobody else uses it").isTrue();
                        assertThat(runtime.alive).as("the reaper did not remove it").contains(container.id());
                        Thread.yield(); // give the others a chance to interfere
                        assertThat(runtime.alive).contains(container.id());
                        inUse.remove(container);
                        if (ThreadLocalRandom.current().nextInt(10) == 0) {
                            pool.discard(container);
                        } else {
                            pool.release(container);
                        }
                    }
                }));
            }
            try {
                for (Future<?> request : requests) {
                    request.get(); // throws if an assertion in the thread failed
                }
                finished.set(true);
                reaper.get();
            } finally {
                finished.set(true);
                executor.shutdownNow(); // if the test failed, do not wait for threads that are stuck
            }
        }

        assertThat(runtime.mostAliveAtOnce.get()).isBetween(2, limit);
        assertThat(pool.containerCount()).isEqualTo(runtime.alive.size());
        // No permit was lost: the function can still use all of its containers at once.
        for (int i = 0; i < limit; i++) {
            pool.acquire();
        }
    }

    /** Deleting a function at the worst moment must not leave a container behind. */
    @Test
    void closingWhileContainersAreHandedBackLeavesNothingBehind() throws Exception {
        try (ExecutorService executor = Executors.newFixedThreadPool(2)) {
            for (int round = 0; round < 2000; round++) {
                FunctionPool pool = pool(1, 0);
                PooledContainer container = acquireAndStart(pool);
                Future<?> release = executor.submit(() -> pool.release(container));
                Future<?> close = executor.submit(pool::close);
                release.get();
                close.get();
                assertThat(runtime.alive).isEmpty();
            }
        }
    }

    private FunctionPool pool(int maxConcurrency, int queueSize) {
        return new FunctionPool("f", runtime,
                TestProperties.with(Path.of("code"), maxConcurrency, queueSize).pool());
    }

    /** What FunctionRunner does with a container. */
    private PooledContainer acquireAndStart(FunctionPool pool) {
        PooledContainer container = pool.acquire();
        if (container.state() == ContainerState.STARTING) {
            container.start(runtime, Path.of("code"), FUNCTION, Duration.ofSeconds(1));
        }
        return container;
    }
}
