package com.minilambda.pool;

import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Scale to zero: regularly stops containers that nobody uses. The decision what may be stopped
 * is made in {@link FunctionPool#stopIdle}.
 */
@Component
public class Reaper {

    private final PoolManager poolManager;

    public Reaper(PoolManager poolManager) {
        this.poolManager = poolManager;
    }

    /** fixedDelay counts from the end of one run to the start of the next, so runs never overlap. */
    @Scheduled(fixedDelayString = "${mini-lambda.pool.reap-interval}")
    void stopIdleContainers() {
        poolManager.stopIdleContainers();
    }
}
