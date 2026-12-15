package com.minilambda.pool;

import com.minilambda.container.AgentConnection;
import com.minilambda.container.ContainerRuntime;
import com.minilambda.function.FunctionEntity;

import java.nio.file.Path;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicReference;

/**
 * One container and its state.
 *
 * <p>Every change of state is a compare-and-set: "if the state is still X, make it Y", done by the
 * processor as a single step. When two threads try to move the same IDLE container, one succeeds
 * and the other is told that it failed. With "if (state == IDLE) state = BUSY" both could see
 * IDLE before either of them writes.
 *
 * <p>Whoever moved the container out of IDLE (or created it) owns it, and only the owner touches
 * it. That is why the other fields need no protection of their own.
 */
public class PooledContainer {

    private final AtomicReference<ContainerState> state = new AtomicReference<>(ContainerState.STARTING);

    // Plain fields are safe here. The owner writes them before its compare-and-set, the next owner
    // reads them after its own, and Java guarantees that it then sees everything written before.
    private String id;
    private AgentConnection connection;

    // Read by the reaper without owning the container, so this one has to be volatile.
    private volatile long idleSinceNanos;

    /** Starts the real container and waits until it is ready. Called by the request that created this object. */
    public void start(ContainerRuntime runtime, Path codeDirectory, FunctionEntity function, Duration timeout) {
        // Stored one by one: if a later step fails, remove() still knows what to clean up.
        id = runtime.start(codeDirectory, function.getHandler(), function.getMemoryMb());
        connection = runtime.connect(id);
        connection.awaitReady(timeout);
        move(ContainerState.STARTING, ContainerState.BUSY);
    }

    /** Takes the container for a request. False if it is not idle, or somebody else was faster. */
    boolean tryClaim() {
        return state.compareAndSet(ContainerState.IDLE, ContainerState.BUSY);
    }

    /** Takes the container in order to stop it. Can never succeed while a request uses it. */
    boolean tryStop() {
        return state.compareAndSet(ContainerState.IDLE, ContainerState.STOPPING);
    }

    /** The owner is finished and the container can be used again. */
    void makeIdle() {
        idleSinceNanos = System.nanoTime(); // before the change of state, so the reaper never sees an old value
        move(ContainerState.BUSY, ContainerState.IDLE);
    }

    /** The owner decided that the container must not be used again. */
    void stopByOwner() {
        // Only the owner can change the state now, so reading it first is safe.
        move(state.get(), ContainerState.STOPPING);
    }

    /** Removes the real container. The state must already be STOPPING. */
    void remove(ContainerRuntime runtime) {
        if (connection != null) {
            connection.close();
        }
        if (id != null) { // null if it could not even be created
            runtime.remove(id);
        }
    }

    boolean hasBeenIdleFor(Duration duration) {
        return state.get() == ContainerState.IDLE && System.nanoTime() - idleSinceNanos >= duration.toNanos();
    }

    /** False if the container died while nobody was using it. */
    boolean isConnected() {
        return connection.isOpen();
    }

    public ContainerState state() {
        return state.get();
    }

    public String id() {
        return id;
    }

    public AgentConnection connection() {
        return connection;
    }

    /** For changes that only the owner makes. They cannot fail unless there is a bug, so be loud. */
    private void move(ContainerState from, ContainerState to) {
        if (from == ContainerState.STOPPING || !state.compareAndSet(from, to)) {
            throw new IllegalStateException("Cannot go from " + from + " to " + to + ", state is " + state.get());
        }
    }
}
