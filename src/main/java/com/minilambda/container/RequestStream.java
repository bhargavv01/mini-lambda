package com.minilambda.container;

import java.io.InputStream;
import java.io.InterruptedIOException;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;

/**
 * The stdin of bridge.py. docker-java wants an InputStream that it can read in its own thread,
 * while we want to hand over requests one by one. A queue connects the two.
 *
 * <p>Why not the JDK's PipedInputStream? It remembers the thread that wrote last, and fails with
 * "Write end dead" once that thread has ended. Here every request is written by a different,
 * short-lived virtual thread, so a reused container would break.
 */
class RequestStream extends InputStream {

    private static final byte[] END = new byte[0];

    private final BlockingQueue<byte[]> chunks = new LinkedBlockingQueue<>();

    // Only used by the single thread that reads, so these need no synchronisation.
    private byte[] current = new byte[0];
    private int position = 0;
    private boolean ended = false;

    void send(byte[] chunk) {
        chunks.add(chunk);
    }

    /** Lets the reading thread finish instead of waiting forever. */
    @Override
    public void close() {
        chunks.add(END);
    }

    @Override
    public int read(byte[] target, int offset, int length) throws InterruptedIOException {
        if (length == 0) {
            return 0;
        }
        while (position == current.length) {
            if (ended) {
                return -1; // the InputStream way of saying "no more data"
            }
            current = takeNextChunk();
            position = 0;
            ended = current == END;
        }
        // Return what there is right away rather than waiting until `target` is full.
        int count = Math.min(length, current.length - position);
        System.arraycopy(current, position, target, offset, count);
        position += count;
        return count;
    }

    @Override
    public int read() throws InterruptedIOException {
        byte[] single = new byte[1];
        return read(single, 0, 1) == -1 ? -1 : single[0] & 0xFF;
    }

    private byte[] takeNextChunk() throws InterruptedIOException {
        try {
            return chunks.take(); // waits until there is something
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new InterruptedIOException("Interrupted while waiting for a request");
        }
    }
}
