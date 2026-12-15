package com.minilambda.container;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.async.ResultCallback;
import com.github.dockerjava.api.command.WaitContainerResultCallback;
import com.github.dockerjava.api.exception.ConflictException;
import com.github.dockerjava.api.exception.DockerClientException;
import com.github.dockerjava.api.exception.NotFoundException;
import com.github.dockerjava.api.model.Capability;
import com.github.dockerjava.api.model.Container;
import com.github.dockerjava.api.model.Frame;
import com.github.dockerjava.api.model.HostConfig;
import com.github.dockerjava.api.model.LogConfig;
import com.github.dockerjava.api.model.Mount;
import com.github.dockerjava.api.model.MountType;
import com.minilambda.MiniLambdaProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/**
 * The only class that talks to Docker. The rest of the code uses these methods, so it can be
 * tested with a fake runtime and without Docker.
 */
@Component
public class ContainerRuntime {

    private static final Logger log = LoggerFactory.getLogger(ContainerRuntime.class);

    // Labels are notes attached to a container. They let us find our own containers again:
    // docker ps --filter label=mini-lambda.instance
    private static final String INSTANCE_LABEL = "mini-lambda.instance";
    private static final String RUN_LABEL = "mini-lambda.run";

    /** Different every time the application starts. */
    private final String runId = UUID.randomUUID().toString();

    private final DockerClient docker;
    private final MiniLambdaProperties.Container settings;

    public ContainerRuntime(DockerClient docker, MiniLambdaProperties properties) {
        this.docker = docker;
        this.settings = properties.container();
    }

    /** Starts a locked-down container for a function and returns its id. */
    public String start(Path codeDirectory, String handler, int memoryMb) {
        String containerId = create(codeDirectory, handler, memoryMb);
        try {
            docker.startContainerCmd(containerId).exec();
            return containerId;
        } catch (RuntimeException e) {
            // The caller never learns the id in this case, so nobody else could clean up.
            remove(containerId);
            throw e;
        }
    }

    private String create(Path codeDirectory, String handler, int memoryMb) {
        try {
            return docker.createContainerCmd(settings.image())
                    .withEnv("HANDLER=" + handler)
                    .withLabels(Map.of(INSTANCE_LABEL, settings.instance(), RUN_LABEL, runId))
                    .withHostConfig(isolation(codeDirectory, memoryMb))
                    .exec()
                    .getId();
        } catch (NotFoundException e) {
            throw new IllegalStateException("Docker image '" + settings.image()
                    + "' not found. Build it with: docker build -t mini-lambda-runtime runtime", e);
        }
    }

    /** All limits of a function container. The user's code is untrusted, so it gets the minimum. */
    private HostConfig isolation(Path codeDirectory, int memoryMb) {
        long memoryBytes = memoryMb * 1024L * 1024L;
        Mount code = new Mount()
                .withType(MountType.BIND)
                .withSource(codeDirectory.toString())
                .withTarget("/function")
                .withReadOnly(true);

        return HostConfig.newHostConfig()
                // No internet, no other containers, no database. Only the container's own localhost.
                .withNetworkMode("none")
                .withMemory(memoryBytes)
                // This is memory + swap. The same value as memory means: no swap. Otherwise a
                // function over its limit would get very slow instead of being stopped.
                .withMemorySwap(memoryBytes)
                .withNanoCPUs((long) (settings.cpus() * 1_000_000_000))
                // Stops fork bombs. Threads count as well.
                .withPidsLimit(settings.pidsLimit())
                // User code cannot change the image's files, and /tmp is the only writable place.
                // /tmp lives in memory, so it counts towards the memory limit and disappears
                // with the container.
                .withReadonlyRootfs(true)
                .withTmpFs(Map.of("/tmp", "rw,noexec,nosuid,size=64m"))
                .withMounts(List.of(code))
                // The non-root user is set in the image. These two make sure it stays that way:
                // no special root powers, and no gaining them through setuid programs.
                .withCapDrop(Capability.ALL)
                .withSecurityOpts(List.of("no-new-privileges"))
                // A tiny first process that cleans up finished child processes.
                .withInit(true)
                // Output that bypasses the agent lands in Docker's log file. Keep that small.
                .withLogConfig(new LogConfig(LogConfig.LoggingType.JSON_FILE,
                        Map.of("max-size", "1m", "max-file", "1")));
    }

    /** Starts bridge.py in the container and connects to its stdin and stdout. */
    public AgentConnection connect(String containerId) {
        AgentConnection connection = new AgentConnection();
        String execId;
        try {
            // -I -S: skip everything Python loads by default that the bridge does not need.
            execId = docker.execCreateCmd(containerId)
                    .withCmd("python", "-I", "-S", "/agent/bridge.py")
                    .withAttachStdin(true)
                    .withAttachStdout(true)
                    .exec()
                    .getId();
        } catch (ConflictException e) {
            // Docker's answer when the container is not running. The user's code can cause
            // this by ending the process while it is being imported.
            throw new ContainerCrashedException("The container stopped while it was starting");
        }

        // exec() returns at once. docker-java then calls these methods from its own thread.
        docker.execStartCmd(execId)
                .withStdIn(connection.requestStream())
                .exec(new ResultCallback.Adapter<Frame>() {
                    @Override
                    public void onNext(Frame frame) {
                        connection.onOutput(frame.getPayload());
                    }

                    @Override
                    public void onComplete() {
                        connection.onClosed();
                        super.onComplete();
                    }

                    @Override
                    public void onError(Throwable error) {
                        // Also the normal end on Windows: its named pipes report the end of the
                        // stream as an IOException. Either way the connection is gone.
                        log.debug("Connection to container {} ended", containerId, error);
                        connection.onClosed();
                    }
                });
        return connection;
    }

    /** After a crash: was the container stopped because it used too much memory? */
    public boolean ranOutOfMemory(String containerId) {
        // The connection can break a moment before Docker has registered that the container
        // stopped, and only then is the OOM flag reliable.
        try (WaitContainerResultCallback stopped = new WaitContainerResultCallback()) {
            docker.waitContainerCmd(containerId).exec(stopped).awaitStatusCode(2, TimeUnit.SECONDS);
        } catch (DockerClientException e) {
            log.debug("Container {} is still running", containerId);
        } catch (IOException e) {
            log.debug("Could not close the wait request for container {}", containerId, e);
        }
        return Boolean.TRUE.equals(docker.inspectContainerCmd(containerId).exec().getState().getOOMKilled());
    }

    /**
     * Kills and deletes a container. Never throws: the caller is done with the container, and
     * a failed cleanup must not replace the result of an invocation.
     */
    public void remove(String containerId) {
        try {
            // force = kill it if it is still running
            docker.removeContainerCmd(containerId).withForce(true).exec();
        } catch (NotFoundException e) {
            log.debug("Container {} was already gone", containerId);
        } catch (RuntimeException e) {
            log.warn("Could not remove container {}", containerId, e);
        }
    }

    /** Containers left behind because the application was killed. Other running copies keep theirs. */
    public void removeContainersOfEarlierRuns() {
        removeAll(false);
    }

    public void removeContainersOfThisRun() {
        removeAll(true);
    }

    private void removeAll(boolean ofThisRun) {
        try {
            List<Container> ours = docker.listContainersCmd()
                    .withShowAll(true) // also those that are not running
                    .withLabelFilter(Map.of(INSTANCE_LABEL, settings.instance()))
                    .exec();
            for (Container container : ours) {
                if (runId.equals(container.getLabels().get(RUN_LABEL)) == ofThisRun) {
                    log.info("Removing leftover container {}", container.getId());
                    remove(container.getId());
                }
            }
        } catch (RuntimeException e) {
            // Without Docker the application can still start, and functions can still be managed.
            log.warn("Could not look for leftover containers. Is Docker running?", e);
        }
    }
}
