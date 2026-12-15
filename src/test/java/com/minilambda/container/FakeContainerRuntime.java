package com.minilambda.container;

import com.minilambda.TestProperties;

import java.nio.file.Path;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Pretends to start containers and keeps count. In this package because it plays the role of
 * docker-java, whose methods on AgentConnection are not public.
 */
public class FakeContainerRuntime extends ContainerRuntime {

    public final Set<String> alive = ConcurrentHashMap.newKeySet();
    public final AtomicInteger started = new AtomicInteger();
    public final AtomicInteger mostAliveAtOnce = new AtomicInteger();
    private final Map<String, AgentConnection> connections = new ConcurrentHashMap<>();

    public FakeContainerRuntime() {
        super(null, TestProperties.with(Path.of("code"), 1, 0));
    }

    @Override
    public String start(Path codeDirectory, String handler, int memoryMb) {
        String id = "c" + started.incrementAndGet();
        alive.add(id);
        mostAliveAtOnce.accumulateAndGet(alive.size(), Math::max);
        return id;
    }

    @Override
    public AgentConnection connect(String containerId) {
        AgentConnection connection = new AgentConnection();
        connection.onOutput("ready\n".getBytes());
        connections.put(containerId, connection);
        return connection;
    }

    @Override
    public void remove(String containerId) {
        if (!alive.remove(containerId)) {
            throw new AssertionError(containerId + " was removed twice");
        }
    }

    /** The container stops without anybody having asked for it. */
    public void crash(String containerId) {
        connections.get(containerId).onClosed();
    }
}
