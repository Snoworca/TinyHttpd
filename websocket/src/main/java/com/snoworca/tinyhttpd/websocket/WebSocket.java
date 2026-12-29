package com.snoworca.tinyhttpd.websocket;

import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.SocketTimeoutException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.CodingErrorAction;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;

import com.snoworca.tinyhttpd.http.Request;
import com.snoworca.tinyhttpd.http.UpgradedConnection;

/**
 * One WebSocket connection (RFC 6455, server side). Send methods may be called from any thread; frames are written
 * whole under one lock, so application sends and pong replies never interleave. The connection keeps a snapshot of
 * the handshake request.
 *
 * <p>The {@code send} methods block while the peer does not read, for up to the send timeout. To send one message to
 * many connections, use {@link #queueText} or {@link #queueBinary}, which never wait for a peer.
 */
public final class WebSocket {

    private static final Charset UTF8 = Charset.forName("UTF-8");

    private static final int OP_CONT = 0, OP_TEXT = 1, OP_BINARY = 2, OP_CLOSE = 8, OP_PING = 9, OP_PONG = 10;

    private final UpgradedConnection conn;

    private final InputStream in;

    private final OutputStream out;

    private final WebSocketListener listener;

    private final WebSocketHandler config;

    /** {@link #close} waits for a send in progress while the peer takes some of it at least this often. */
    private static final long STUCK_SEND_MS = 2000;

    /** Frames are written in pieces of this size, to see whether the peer takes any. */
    private static final int WRITE_PIECE_BYTES = 16 * 1024;

    /** Fair, so that close() gets its turn against a thread that sends without a break. */
    private final ReentrantLock writeLock = new ReentrantLock(true);

    /** When the peer last took a piece of a frame. */
    private volatile long lastProgress;

    private final SendQueue queue;

    private final String path;

    private final String query;

    private final String remoteAddr;

    private final List<String> headerNames;

    private final List<String> headerValues;

    private final Map<String, List<String>> queryParams;

    private final String subprotocol;

    private volatile boolean closeSent;

    /** When the peer must have answered our close frame, 0 before it was sent. */
    private volatile long closeDeadline;

    private volatile boolean open = true;

    private Object attachment;

    WebSocket(UpgradedConnection conn, Request handshake, String subprotocol, WebSocketListener listener,
            WebSocketHandler config) {
        this.conn = conn;
        this.in = conn.getInputStream();
        this.out = conn.getOutputStream();
        this.listener = listener;
        this.config = config;
        this.queue = new SendQueue(this, config.maxQueuedBytes);
        this.subprotocol = subprotocol;
        this.path = handshake.getPath();
        this.query = handshake.getQueryString();
        this.remoteAddr = handshake.getRemoteAddr();
        this.queryParams = handshake.getQueryParameterMap();
        java.util.ArrayList<String> names = new java.util.ArrayList<String>();
        java.util.ArrayList<String> values = new java.util.ArrayList<String>();
        for (String n : handshake.getHeaderNames()) {
            for (String v : handshake.getHeaders(n)) {
                names.add(n);
                values.add(v);
            }
        }
        this.headerNames = Collections.unmodifiableList(names);
        this.headerValues = Collections.unmodifiableList(values);
    }

    // ------------------------------------------------------------------ handshake snapshot

    /** @return the decoded path of the handshake request */
    public String getPath() {
        return path;
    }

    /** @return the raw query of the handshake request, or null */
    public String getQueryString() {
        return query;
    }

    /**
     * @param name query parameter
     * @return its first value, or null
     */
    public String getQueryParameter(String name) {
        List<String> v = queryParams.get(name);
        return v == null || v.isEmpty() ? null : v.get(0);
    }

    /**
     * @param name header name, case-insensitive
     * @return the first value from the handshake, or null
     */
    public String getHeader(String name) {
        for (int i = 0; i < headerNames.size(); i++) {
            if (headerNames.get(i).equalsIgnoreCase(name)) {
                return headerValues.get(i);
            }
        }
        return null;
    }

    /** @return the client address */
    public String getRemoteAddr() {
        return remoteAddr;
    }

    /** @return the negotiated subprotocol, or null */
    public String getSubprotocol() {
        return subprotocol;
    }

    /** @return an application object stored with {@link #setAttachment} */
    public Object getAttachment() {
        return attachment;
    }

    /** @param attachment any application object */
    public void setAttachment(Object attachment) {
        this.attachment = attachment;
    }

    /** @return true until a close frame was sent or the connection dropped */
    public boolean isOpen() {
        return open && !closeSent;
    }

    // ------------------------------------------------------------------ sending

    /**
     * @param text message
     * @throws IOException if closed or the write fails
     */
    public void sendText(String text) throws IOException {
        sendFrame(OP_TEXT, text.getBytes(UTF8));
    }

    /**
     * @param data message
     * @throws IOException if closed or the write fails
     */
    public void sendBinary(byte[] data) throws IOException {
        sendFrame(OP_BINARY, data);
    }

    /**
     * Sends in the background and returns at once. A peer that reads too slowly to keep its queue under
     * {@code maxQueuedBytes} is dropped. Queued messages keep their order, but not relative to {@link #sendText};
     * those still queued when the connection closes are lost.
     *
     * @param text message
     * @throws IOException if closed, or dropped because its queue is full
     */
    public void queueText(String text) throws IOException {
        queue.add(OP_TEXT, text.getBytes(UTF8));
    }

    /**
     * Like {@link #queueText}.
     *
     * @param data message, not copied
     * @throws IOException if closed, or dropped because its queue is full
     */
    public void queueBinary(byte[] data) throws IOException {
        queue.add(OP_BINARY, data);
    }

    /** Drops the connection at once, without a close frame; never blocks and may be called from any thread. */
    public void abort() {
        open = false;
        conn.close();
    }

    /** A send failed: drops the connection, but leaves a closing handshake its chance to finish. */
    void abortUnlessClosing() {
        if (!closeSent) {
            abort();
        }
    }

    /**
     * @param payload at most 125 bytes
     * @throws IOException if closed or the write fails
     */
    public void ping(byte[] payload) throws IOException {
        if (payload.length > 125) {
            throw new IllegalArgumentException("control frame payload over 125 bytes");
        }
        sendFrame(OP_PING, payload);
    }

    /**
     * Starts the closing handshake; the connection ends when the peer answers or after a short wait. Messages that
     * arrive meanwhile are discarded. If a send is stuck on a peer that does not read, the connection is dropped.
     *
     * @param code close code: 1000-1003, 1007-1014 or 3000-4999
     * @param reason reason, cut to 123 UTF-8 bytes
     * @throws IllegalArgumentException if the code may not be sent (RFC 6455 7.4)
     */
    public void close(int code, String reason) {
        if (!sendableCloseCode(code)) {
            throw new IllegalArgumentException("close code " + code);
        }
        byte[] r = reason == null ? new byte[0] : reason.getBytes(UTF8);
        if (r.length > 123) {
            int end = 123;
            while ((r[end] & 0xc0) == 0x80) {
                end--; // not inside a character
            }
            r = java.util.Arrays.copyOf(r, end);
        }
        byte[] payload = new byte[2 + r.length];
        payload[0] = (byte) (code >> 8);
        payload[1] = (byte) code;
        System.arraycopy(r, 0, payload, 2, r.length);
        if (!lockForClose()) {
            abort();
            return;
        }
        int wait = Math.max(1000, Math.min(config.pingIntervalMillis, 5000));
        try {
            if (closeSent || !open) {
                return;
            }
            closeSent = true;
            closeDeadline = now() + wait;
            conn.closeAfter(wait + 1000); // also ends a read in progress
            writeFrame(OP_CLOSE, payload);
        } catch (IOException e) {
            open = false;
        } finally {
            writeLock.unlock();
        }
        try {
            conn.setReadTimeout(wait);
        } catch (IOException ignored) {
            // the read loop ends either way
        }
    }

    /** @return false if a send is stuck on a peer that does not read */
    private boolean lockForClose() {
        try {
            long waitingSince = now();
            while (!writeLock.tryLock(STUCK_SEND_MS / 4, TimeUnit.MILLISECONDS)) {
                if (now() - Math.max(waitingSince, lastProgress) >= STUCK_SEND_MS) {
                    return false;
                }
            }
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return writeLock.tryLock();
        }
    }

    void sendFrame(int opcode, byte[] payload) throws IOException {
        writeLock.lock();
        try {
            if (closeSent || !open) {
                throw new IOException("websocket closed");
            }
            try {
                writeFrame(opcode, payload);
            } catch (IOException e) {
                open = false;
                throw e;
            }
        } finally {
            writeLock.unlock();
        }
    }

    private static long now() {
        return System.nanoTime() / 1000000;
    }

    /** Holding writeLock: small frames are one write (header and payload together). */
    private void writeFrame(int opcode, byte[] payload) throws IOException {
        int len = payload.length;
        int headerLen = len < 126 ? 2 : len <= 0xffff ? 4 : 10;
        byte[] frame = new byte[headerLen + len];
        frame[0] = (byte) (0x80 | opcode);
        if (len < 126) {
            frame[1] = (byte) len;
        } else if (len <= 0xffff) {
            frame[1] = 126;
            frame[2] = (byte) (len >> 8);
            frame[3] = (byte) len;
        } else {
            frame[1] = 127;
            for (int i = 0; i < 8; i++) {
                frame[2 + i] = (byte) ((long) len >> (56 - 8 * i));
            }
        }
        System.arraycopy(payload, 0, frame, headerLen, len);
        long start = now();
        int timeout = conn.getWriteTimeout();
        for (int off = 0; off < frame.length; off += WRITE_PIECE_BYTES) {
            if (now() - start > timeout) { // the server's own limit is per piece
                conn.close();
                throw new SocketTimeoutException("frame not sent within " + timeout + " ms");
            }
            out.write(frame, off, Math.min(WRITE_PIECE_BYTES, frame.length - off));
            lastProgress = now();
        }
    }

    // ------------------------------------------------------------------ reading

    /** Thrown to close with a code. */
    private static final class Fail extends Exception {

        private static final long serialVersionUID = 1L;

        final int code;

        Fail(int code, String message) {
            super(message);
            this.code = code;
        }
    }

    /** Runs the read loop on the handler thread until the connection ends. */
    void run() {
        int closeCode = CloseCodes.ABNORMAL;
        String closeReason = "";
        conn.onServerStop(new Runnable() {

            @Override
            public void run() {
                close(CloseCodes.GOING_AWAY, "server stopping");
            }
        });
        try {
            conn.setReadTimeout(config.pingIntervalMillis);
            if (config.sendTimeoutMillis > 0) {
                conn.setWriteTimeout(config.sendTimeoutMillis);
            }
            listener.onOpen(this);
            boolean awaitingPong = false;
            int messageOp = -1;
            ByteArrayOutputStream message = null;
            while (true) {
                int b0;
                try {
                    checkCloseDeadline();
                    b0 = in.read();
                } catch (SocketTimeoutException idle) {
                    if (closeSent || awaitingPong) {
                        closeCode = closeSent ? closeCode : CloseCodes.GOING_AWAY;
                        if (!closeSent) {
                            close(CloseCodes.GOING_AWAY, "ping timeout");
                        }
                        break;
                    }
                    ping(new byte[0]);
                    awaitingPong = true;
                    continue;
                }
                if (b0 < 0) {
                    break;
                }
                awaitingPong = false;
                int b1 = readByte();
                boolean fin = (b0 & 0x80) != 0;
                int opcode = b0 & 0x0f;
                if ((b0 & 0x70) != 0) {
                    throw new Fail(CloseCodes.PROTOCOL_ERROR, "reserved bits set");
                }
                if ((b1 & 0x80) == 0) {
                    throw new Fail(CloseCodes.PROTOCOL_ERROR, "client frame not masked");
                }
                long len = b1 & 0x7f;
                if (len == 126) {
                    len = readByte() << 8 | readByte();
                } else if (len == 127) {
                    len = 0;
                    for (int i = 0; i < 8; i++) {
                        len = len << 8 | readByte();
                    }
                    if (len < 0) {
                        throw new Fail(CloseCodes.PROTOCOL_ERROR, "bad length");
                    }
                }
                boolean control = opcode >= 8;
                if (control && (len > 125 || !fin)) {
                    throw new Fail(CloseCodes.PROTOCOL_ERROR, "bad control frame");
                }
                if (len > config.maxFramePayloadBytes) {
                    throw new Fail(CloseCodes.MESSAGE_TOO_BIG, "frame too large");
                }
                if (opcode == OP_CONT && message != null && message.size() + len > config.maxMessageBytes) {
                    throw new Fail(CloseCodes.MESSAGE_TOO_BIG, "message too large"); // before holding the payload too
                }
                byte[] mask = readFully(new byte[4]);
                byte[] payload = readPayload((int) len);
                for (int i = 0; i < payload.length; i++) {
                    payload[i] ^= mask[i & 3];
                }
                switch (opcode) {
                    case OP_TEXT:
                    case OP_BINARY:
                        if (messageOp >= 0) {
                            throw new Fail(CloseCodes.PROTOCOL_ERROR, "new message inside a fragmented one");
                        }
                        if (fin) {
                            deliver(opcode, payload);
                        } else {
                            messageOp = opcode;
                            message = new ByteArrayOutputStream();
                            message.write(payload, 0, payload.length);
                        }
                        break;
                    case OP_CONT:
                        if (messageOp < 0) {
                            throw new Fail(CloseCodes.PROTOCOL_ERROR, "continuation without a message");
                        }
                        message.write(payload, 0, payload.length);
                        if (fin) {
                            byte[] whole = message.toByteArray();
                            message = null;
                            int op = messageOp;
                            messageOp = -1;
                            deliver(op, whole);
                        }
                        break;
                    case OP_PING:
                        writeUnlessClosing(OP_PONG, payload);
                        break;
                    case OP_PONG:
                        break;
                    case OP_CLOSE:
                        if (payload.length == 1) {
                            throw new Fail(CloseCodes.PROTOCOL_ERROR, "bad close payload");
                        }
                        closeCode = payload.length >= 2 ? (payload[0] & 0xff) << 8 | payload[1] & 0xff
                                : CloseCodes.NO_STATUS;
                        if (payload.length >= 2 && !sendableCloseCode(closeCode)) {
                            throw new Fail(CloseCodes.PROTOCOL_ERROR, "invalid close code " + closeCode);
                        }
                        closeReason = payload.length > 2 ? decodeText(payload, 2) : "";
                        writeUnlessClosing(OP_CLOSE,
                                payload.length >= 2 ? new byte[] {payload[0], payload[1]} : new byte[0]);
                        return;
                    default:
                        throw new Fail(CloseCodes.PROTOCOL_ERROR, "unknown opcode " + opcode);
                }
            }
        } catch (Fail f) {
            closeCode = f.code;
            closeReason = f.getMessage();
            close(f.code, f.getMessage());
        } catch (IOException e) {
            closeCode = CloseCodes.ABNORMAL;
        } catch (RuntimeException e) {
            closeCode = CloseCodes.INTERNAL_ERROR;
            close(CloseCodes.INTERNAL_ERROR, "");
            throw e;
        } finally {
            open = false;
            queue.end();
            try {
                listener.onClose(this, closeCode, closeReason);
            } finally {
                conn.close();
            }
        }
    }

    private void writeUnlessClosing(int opcode, byte[] payload) throws IOException {
        writeLock.lock();
        try {
            if (!closeSent) {
                closeSent = opcode == OP_CLOSE;
                writeFrame(opcode, payload);
            }
        } finally {
            writeLock.unlock();
        }
    }

    /** The per-read timeout alone would let a peer that keeps sending ignore our close frame forever. */
    private void checkCloseDeadline() throws SocketTimeoutException {
        long d = closeDeadline;
        if (d != 0 && now() - d > 0) {
            throw new SocketTimeoutException("close was not answered");
        }
    }

    private void deliver(int opcode, byte[] payload) throws Fail {
        if (!isOpen()) {
            return; // the application is done with this peer
        }
        if (opcode == OP_TEXT) {
            listener.onText(this, decodeText(payload, 0));
        } else {
            listener.onBinary(this, payload);
        }
    }

    /** RFC 6455 7.4: 1004-1006 and 1015 are reserved, below 1000 and 1016-2999 unassigned or for extensions. */
    private static boolean sendableCloseCode(int code) {
        return code >= 1000 && code <= 1003 || code >= 1007 && code <= 1014 || code >= 3000 && code <= 4999;
    }

    private static String decodeText(byte[] b, int off) throws Fail {
        try {
            return UTF8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(b, off, b.length - off))
                    .toString();
        } catch (CharacterCodingException e) {
            throw new Fail(CloseCodes.INVALID_PAYLOAD, "invalid UTF-8");
        }
    }

    /** Mid-frame read: a timeout here ends the connection (the parser cannot resume). */
    private int readByte() throws IOException {
        checkCloseDeadline();
        int b = in.read();
        if (b < 0) {
            throw new EOFException("connection closed inside a frame");
        }
        return b;
    }

    /** Reads a payload, growing the buffer as bytes arrive: a declared length alone reserves no memory. */
    private byte[] readPayload(int len) throws IOException {
        if (len <= 64 * 1024) {
            return readFully(new byte[len]);
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream(64 * 1024);
        byte[] chunk = new byte[16 * 1024];
        int left = len;
        while (left > 0) {
            checkCloseDeadline();
            int n = in.read(chunk, 0, Math.min(chunk.length, left));
            if (n < 0) {
                throw new EOFException("connection closed inside a frame");
            }
            out.write(chunk, 0, n);
            left -= n;
        }
        return out.toByteArray();
    }

    private byte[] readFully(byte[] b) throws IOException {
        int off = 0;
        while (off < b.length) {
            checkCloseDeadline();
            int n = in.read(b, off, b.length - off);
            if (n < 0) {
                throw new EOFException("connection closed inside a frame");
            }
            off += n;
        }
        return b;
    }
}
