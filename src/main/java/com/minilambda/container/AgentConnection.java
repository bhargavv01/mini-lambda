package com.minilambda.container;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * The open channel to the agent in one container, see runtime/bridge.py for the protocol: we
 * send one line and get one line back. Only one invocation may use a connection at a time.
 *
 * <p>Two threads are involved. docker-java's thread delivers output through {@link #onOutput} and
 * {@link #onClosed}, and the request's thread waits in {@link #nextLine}. The queue passes the
 * lines between them safely. This class knows nothing about Docker, so it is easy to test.
 */
public class AgentConnection implements AutoCloseable {

    /**
     * The agent limits results and logs itself, but it shares a process with the user's code and
     * so cannot be trusted. Without this limit a malicious function could fill the platform's memory.
     */
    static final int MAX_LINE_BYTES = 4 * 1024 * 1024;

    private final RequestStream requests = new RequestStream();

    /** Lines received. An empty Optional means "the stream was closed". */
    private final BlockingQueue<Optional<String>> lines = new LinkedBlockingQueue<>();

    /** volatile, because docker-java's thread writes it and request threads read it. */
    private volatile boolean open = true;

    /** The line being received. Output arrives in pieces that can end in the middle of a line. */
    private final ByteArrayOutputStream partialLine = new ByteArrayOutputStream();

    /** Waits for the "ready" line, which comes once the user's code has been imported. */
    public void awaitReady(Duration timeout) {
        String line = nextLine(timeout, "The container did not start within " + timeout.toMillis() + " ms");
        if (!line.equals("ready")) {
            throw new ContainerCrashedException("The container sent an unexpected first line");
        }
    }

    /**
     * Sends one request and waits for its response.
     *
     * @param json must not contain line breaks, because a line break ends the request
     */
    public String invoke(String json, Duration timeout) {
        requests.send((json + "\n").getBytes(StandardCharsets.UTF_8));
        return nextLine(timeout, "The function did not finish within " + timeout.toMillis() + " ms");
    }

    private String nextLine(Duration timeout, String timeoutMessage) {
        Optional<String> line;
        try {
            line = lines.poll(timeout.toMillis(), TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt(); // keep the information that we were interrupted
            throw new IllegalStateException("Interrupted while waiting for the container", e);
        }
        if (line == null) { // poll() returns null when the time is up
            throw new ContainerTimeoutException(timeoutMessage);
        }
        return line.orElseThrow(() -> new ContainerCrashedException("The container stopped before it answered"));
    }

    /** False once the container has stopped, for example because it crashed while it was idle. */
    public boolean isOpen() {
        return open;
    }

    /** What docker-java sends to the container's stdin. */
    InputStream requestStream() {
        return requests;
    }

    /** Called by docker-java's thread for every piece of output. */
    void onOutput(byte[] bytes) {
        for (byte b : bytes) {
            if (b == '\n') {
                lines.add(Optional.of(partialLine.toString(StandardCharsets.UTF_8)));
                partialLine.reset();
            } else if (partialLine.size() < MAX_LINE_BYTES) {
                partialLine.write(b);
            } else {
                onClosed(); // treated like a crash, and the container is removed
                return;
            }
        }
    }

    /** Called by docker-java's thread when the stream ends, normally or with an error. */
    void onClosed() {
        open = false;
        lines.add(Optional.empty());
    }

    /** Ends stdin. The rest of the stream ends when the container is removed. */
    @Override
    public void close() {
        requests.close();
    }
}
