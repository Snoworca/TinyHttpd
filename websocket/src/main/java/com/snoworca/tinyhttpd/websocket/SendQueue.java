package com.snoworca.tinyhttpd.websocket;

import java.io.IOException;
import java.util.ArrayDeque;

/**
 * Messages waiting for one peer. A daemon thread writes them; it exists only while the connection has something to
 * send (and a few seconds longer), so quiet connections cost nothing and there are never more than connections.
 */
final class SendQueue {

    private static final long THREAD_KEEP_ALIVE_MS = 5000;

    private static final int THREAD_STACK_BYTES = 128 * 1024;

    private static final class Message {

        final int opcode;

        final byte[] payload;

        Message(int opcode, byte[] payload) {
            this.opcode = opcode;
            this.payload = payload;
        }
    }

    private final WebSocket ws;

    private final int maxBytes;

    // guarded by this
    private final ArrayDeque<Message> messages = new ArrayDeque<Message>();

    /** Payload bytes queued or being written. */
    private long bytes;

    private boolean threadRunning;

    private boolean ended;

    SendQueue(WebSocket ws, int maxBytes) {
        this.ws = ws;
        this.maxBytes = maxBytes;
    }

    /** Never blocks on the peer. */
    void add(int opcode, byte[] payload) throws IOException {
        synchronized (this) {
            if (ended || !ws.isOpen()) {
                throw new IOException("websocket closed");
            }
            // A message larger than the limit may pass alone; empty ones count too, or they would be unlimited.
            if (bytes == 0 || bytes + cost(payload) <= maxBytes) {
                messages.add(new Message(opcode, payload));
                bytes += cost(payload);
                if (threadRunning) {
                    notifyAll();
                } else {
                    startThread();
                }
                return;
            }
            end();
        }
        ws.abort();
        throw new IOException("peer reads too slowly, dropped");
    }

    /** Bytes held for a message, with a rough allowance for its objects. */
    private static long cost(byte[] payload) {
        return payload.length + 64L;
    }

    /** Holding the lock. */
    private void startThread() {
        Thread t = new Thread(null, new Runnable() {

            @Override
            public void run() {
                drain();
            }
        }, "tinyhttpd-ws-send", THREAD_STACK_BYTES);
        t.setDaemon(true);
        t.start();
        threadRunning = true;
    }

    private void drain() {
        try {
            for (Message m; (m = next()) != null;) {
                ws.sendFrame(m.opcode, m.payload);
                synchronized (this) {
                    bytes -= cost(m.payload);
                }
            }
        } catch (IOException e) {
            end();
            ws.abortUnlessClosing(); // the read loop notices and reports the close
        }
    }

    /** @return the next message, or null when this thread should exit */
    private synchronized Message next() {
        long deadline = System.nanoTime() / 1000000 + THREAD_KEEP_ALIVE_MS;
        while (!ended && messages.isEmpty()) {
            long left = deadline - System.nanoTime() / 1000000;
            if (left <= 0) {
                break;
            }
            try {
                wait(left);
            } catch (InterruptedException e) {
                break;
            }
        }
        if (messages.isEmpty()) {
            threadRunning = false; // with the lock held, so add() starts another thread for a later message
            return null;
        }
        return messages.poll();
    }

    /** Drops what is queued and lets the thread exit. */
    synchronized void end() {
        ended = true;
        messages.clear();
        notifyAll();
    }
}
