package com.minilambda.pool;

import com.minilambda.MiniLambdaProperties;
import com.minilambda.container.ContainerRuntime;
import com.minilambda.function.FunctionNotFoundException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * The containers of one function.
 *
 * <p>A semaphore is a number of permits: acquire() takes one, or waits until there is one. Two of
 * them control everything:
 * <ul>
 *   <li>{@code admission} has (max concurrency + queue size) permits. Every request needs one from
 *       start to end. None left means that all containers are busy and the queue is full: 429.</li>
 *   <li>{@code slots} has (max concurrency) permits. A slot is the right to own one container.
 *       Requests waiting for a slot ARE the queue, and the semaphore serves them in order.</li>
 * </ul>
 *
 * <p><b>The rule that makes this work:</b> every container that is not IDLE has an owner, and the
 * owner holds a slot. So with N slots, at most N containers are busy, starting or stopping.
 */
public class FunctionPool {

    private static final Logger log = LoggerFactory.getLogger(FunctionPool.class);

    private final String functionName;
    private final ContainerRuntime runtime;
    private final int maxContainers;

    private final Semaphore admission;
    private final Semaphore slots;

    // This list can be read while others change it. It copies itself on every change, which is
    // cheap here because it has only a few entries and changes rarely.
    private final List<PooledContainer> containers = new CopyOnWriteArrayList<>();

    /** Containers that exist or are about to. Separate from the list to allow "add one if below the limit". */
    private final AtomicInteger containerCount = new AtomicInteger();

    private volatile boolean closed = false;

    FunctionPool(String functionName, ContainerRuntime runtime, MiniLambdaProperties.Pool settings) {
        this.functionName = functionName;
        this.runtime = runtime;
        this.maxContainers = settings.maxConcurrency();
        this.admission = new Semaphore(settings.maxConcurrency() + settings.queueSize());
        this.slots = new Semaphore(settings.maxConcurrency(), true); // true = first come, first served
    }

    /**
     * Returns a container that belongs to the caller, waiting in the queue if necessary. It is
     * either BUSY (warm, ready to use) or STARTING (new, the caller has to start it).
     *
     * <p>The caller must hand it back with {@link #release} or {@link #discard}, whatever happens.
     */
    public PooledContainer acquire() {
        if (!admission.tryAcquire()) { // does not wait
            throw new TooManyRequestsException(functionName);
        }
        try {
            slots.acquire(); // waits. This costs little, because requests run on virtual threads.
        } catch (InterruptedException e) {
            admission.release();
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while waiting for a container", e);
        }
        try {
            return claimOrCreate();
        } catch (RuntimeException e) {
            leave();
            throw e;
        }
    }

    /**
     * Needs a slot. Usually the first round succeeds. Another one is needed if, for example,
     * we look at container 1 while it is busy, then it becomes idle, and then the reaper takes
     * container 2 just before we look at that one. We have found nothing although container 1 is free.
     * Starting another container then could exceed the limit, so we look again instead.
     *
     * <p>It cannot go on forever: we hold a slot, so the others own at most (max - 1)
     * containers. Either one is idle or there is room for a new one.
     */
    private PooledContainer claimOrCreate() {
        while (!closed) {
            // Always in the same order, so that the containers at the end are left alone when
            // there is little traffic. They then become idle long enough to be stopped.
            for (PooledContainer container : containers) {
                if (container.tryClaim()) {
                    if (container.isConnected()) {
                        return container;
                    }
                    log.info("Container of '{}' died while it was idle", functionName);
                    stop(container);
                }
            }
            if (reserveContainer()) {
                PooledContainer container = new PooledContainer();
                containers.add(container);
                return container;
            }
            Thread.onSpinWait(); // tells the processor that this is a short waiting loop
        }
        throw new FunctionNotFoundException(functionName); // deleted while we were waiting
    }

    /** Adds one to the count, but only if it is below the limit, as a single step. */
    private boolean reserveContainer() {
        int before = containerCount.getAndUpdate(count -> count < maxContainers ? count + 1 : count);
        return before < maxContainers;
    }

    /** Hands back a container that can be used again. */
    public void release(PooledContainer container) {
        try {
            container.makeIdle();
            // Looking at `closed` AFTER making it idle is important. close() does the opposite:
            // it sets `closed` and then looks for idle containers. Whatever the timing, at least one
            // of the two finds this container, and tryStop() makes sure that only one removes it.
            if (closed && container.tryStop()) {
                remove(container);
            }
        } finally {
            leave();
        }
    }

    /** Hands back a container that is broken or possibly stuck. It is killed. */
    public void discard(PooledContainer container) {
        try {
            stop(container);
        } finally {
            leave();
        }
    }

    /** Stops containers that nobody has used for a while. */
    void stopIdle(Duration idleTimeout) {
        for (PooledContainer container : containers) {
            if (!container.hasBeenIdleFor(idleTimeout)) {
                continue;
            }
            // A container that is being stopped needs an owner with a slot as well. Otherwise a
            // request could hold a slot and find neither an idle container nor room for a new one.
            if (!slots.tryAcquire()) {
                return; // everything is in use, so this is no time to stop containers
            }
            try {
                // Fails if a request has claimed the container since we looked.
                if (container.tryStop()) {
                    remove(container);
                    log.info("Stopped an idle container of '{}', {} left", functionName, containerCount.get());
                }
            } finally {
                slots.release();
            }
        }
    }

    /** The function was deleted. Running invocations may finish, and waiting ones are turned away. */
    void close() {
        closed = true;
        for (PooledContainer container : containers) {
            if (container.tryStop()) {
                remove(container);
            }
        }
    }

    int containerCount() {
        return containerCount.get();
    }

    private void stop(PooledContainer container) {
        container.stopByOwner();
        remove(container);
    }

    private void remove(PooledContainer container) {
        container.remove(runtime);
        containers.remove(container);
        // Last, so that a replacement can only start once the old container is really gone.
        containerCount.decrementAndGet();
    }

    private void leave() {
        slots.release();
        admission.release();
    }
}
