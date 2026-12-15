package com.minilambda.pool;

import com.minilambda.MiniLambdaProperties;
import com.minilambda.container.ContainerRuntime;
import com.minilambda.function.FunctionEntity;
import jakarta.annotation.PreDestroy;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/** Keeps one {@link FunctionPool} per function, and cleans up when the application starts and stops. */
@Component
public class PoolManager {

    private final ContainerRuntime runtime;
    private final MiniLambdaProperties.Pool settings;

    // The key is the id and not the name: a function that is deleted and created again is
    // a different function with different code, and must not get the old containers.
    private final Map<Long, FunctionPool> pools = new ConcurrentHashMap<>();

    public PoolManager(ContainerRuntime runtime, MiniLambdaProperties properties) {
        this.runtime = runtime;
        this.settings = properties.pool();
    }

    public FunctionPool poolOf(FunctionEntity function) {
        // computeIfAbsent creates at most one pool per key, even if many first requests arrive at
        // the same time. With two pools, the function could get twice its limit.
        return pools.computeIfAbsent(function.getId(),
                id -> new FunctionPool(function.getName(), runtime, settings));
    }

    /** Called when a function has been deleted. */
    public void closePool(Long functionId) {
        FunctionPool pool = pools.remove(functionId);
        if (pool != null) {
            pool.close();
        }
    }

    public void stopIdleContainers() {
        pools.values().forEach(pool -> pool.stopIdle(settings.idleTimeout()));
    }

    /** If the application was killed last time, its containers are still running. */
    @EventListener(ApplicationReadyEvent.class)
    public void removeLeftovers() {
        runtime.removeContainersOfEarlierRuns();
    }

    /**
     * Spring calls this on a normal shutdown. Before that, it stops accepting requests and gives
     * the running ones some time to finish.
     */
    @PreDestroy
    public void shutdown() {
        pools.values().forEach(FunctionPool::close);
        runtime.removeContainersOfThisRun(); // those that are still busy
    }
}
