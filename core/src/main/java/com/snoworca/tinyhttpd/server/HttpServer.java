package com.snoworca.tinyhttpd.server;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.logging.Level;

import com.snoworca.tinyhttpd.ServerConfig;
import com.snoworca.tinyhttpd.ServerStats;
import com.snoworca.tinyhttpd.log.TinyLog;

/**
 * Internal API, may change without notice. The engine behind {@code TinyHttpd}: an acceptor per listener, a bounded
 * worker pool with a wait queue, and a watchdog that enforces write timeouts and evicts idle connections.
 */
public final class HttpServer {

    static final int NEW = 0, STARTED = 1, STOPPING = 2, STOPPED = 3;

    final ServerConfig config;

    final TinyLog log;

    final WorkerPool pool;

    final BufferPool outputBuffers;

    final BufferPool sendFileBuffers;

    /** Every live connection, for the watchdog, eviction and shutdown. */
    final Set<Connection> registry = Collections.newSetFromMap(new ConcurrentHashMap<Connection, Boolean>());

    private final AddressCounter perAddress = new AddressCounter();

    private final AddressCounter upgradedPerAddress = new AddressCounter();

    private final List<Lingering> lingering = new ArrayList<Lingering>();

    private final Object stateLock = new Object();

    private volatile int state = NEW;

    private volatile boolean underLoad;

    /** A bound listener with its acceptor thread. */
    final class Bound {

        final ServerConfig.Listener listener;

        final ServerSocket socket;

        Thread acceptor;

        Bound(ServerConfig.Listener listener, ServerSocket socket) {
            this.listener = listener;
            this.socket = socket;
        }
    }

    private final List<Bound> bound = new ArrayList<Bound>();

    private Thread watchdog;

    private final ServerSocketSource socketSource;

    final AtomicLong accepted = new AtomicLong(), requests = new AtomicLong(), rejectedOverCapacity = new AtomicLong(),
            rejectedPerAddress = new AtomicLong(), idleTimeouts = new AtomicLong(), headerTimeouts = new AtomicLong(),
            bodyReadTimeouts = new AtomicLong(), writeTimeouts = new AtomicLong(), evictions = new AtomicLong(),
            slowConsumerCloses = new AtomicLong(), socketWrites = new AtomicLong();

    final AtomicInteger eventStreams = new AtomicInteger(), upgraded = new AtomicInteger();

    /** Accepted sockets not yet closed, including ones queued or being handed to a worker. */
    final AtomicInteger open = new AtomicInteger();

    private volatile int workersLeftAfterStop;

    /** Opens the listening socket; replaced in tests to simulate accept failures. */
    interface ServerSocketSource {

        ServerSocket open(ServerConfig.Listener listener) throws IOException;
    }

    /** @param config settings */
    public HttpServer(ServerConfig config) {
        this(config, null);
    }

    HttpServer(ServerConfig config, ServerSocketSource source) {
        this.config = config;
        this.log = config.logger;
        this.socketSource = source != null ? source : new ServerSocketSource() {

            @Override
            public ServerSocket open(ServerConfig.Listener l) throws IOException {
                ServerSocket ss = new ServerSocket();
                ss.setReuseAddress(true);
                try {
                    ss.bind(new InetSocketAddress(l.bindAddress, l.port), 128);
                } catch (IOException e) {
                    ss.close();
                    throw e;
                }
                return ss;
            }
        };
        ThreadFactory tf = config.threadFactory != null ? config.threadFactory : new DefaultThreadFactory(config, log);
        this.pool = new WorkerPool(this, tf);
        this.outputBuffers = new BufferPool(config.outputBufferBytes, (int) Math.min(Integer.MAX_VALUE,
                (long) config.getMaxWorkers() + config.getMaxEventStreams() + config.getMaxUpgradedConnections()));
        this.sendFileBuffers = new BufferPool(config.sendFileBufferBytes, config.sendFileBuffers);
    }

    /**
     * Binds on the calling thread, then starts the acceptor and watchdog.
     *
     * @throws IOException if binding fails
     */
    public void start() throws IOException {
        synchronized (stateLock) {
            if (state != NEW) {
                throw new IllegalStateException("a server can be started once");
            }
            for (ServerConfig.Listener l : config.listeners) {
                if (l.tls != null) {
                    Tls.validate(l.tls, log);
                }
            }
            try {
                for (ServerConfig.Listener l : config.listeners) {
                    bound.add(new Bound(l, socketSource.open(l)));
                }
            } catch (IOException | RuntimeException e) {
                for (Bound b : bound) {
                    closeQuietly(b.socket);
                }
                bound.clear();
                throw e;
            }
            state = STARTED;
        }
        for (final Bound b : bound) {
            b.acceptor = new Thread(new Runnable() {

                @Override
                public void run() {
                    acceptLoop(b);
                }
            }, "tinyhttpd-acceptor-" + b.socket.getLocalPort());
            b.acceptor.setDaemon(config.daemon);
        }
        watchdog = new Thread(new Runnable() {

            @Override
            public void run() {
                watchdogLoop();
            }
        }, "tinyhttpd-watchdog");
        watchdog.setDaemon(true);
        for (Bound b : bound) {
            b.acceptor.start();
        }
        watchdog.start();
    }

    /**
     * @param index listener index
     * @return the bound port, or the configured one before start
     */
    public int getPort(int index) {
        synchronized (stateLock) {
            return index < bound.size() ? bound.get(index).socket.getLocalPort() : config.listeners.get(index).port;
        }
    }

    /** @return true between start and the end of stop */
    public boolean isAlive() {
        return state == STARTED || state == STOPPING;
    }

    boolean isStopping() {
        return state >= STOPPING;
    }

    boolean isUnderLoad() {
        return underLoad;
    }

    // ---------------------------------------------------------------- accept

    void acceptLoop(Bound b) {
        int failures = 0;
        while (state == STARTED) {
            Socket s;
            try {
                s = b.socket.accept();
                failures = 0;
            } catch (Throwable e) { // an Error (no memory, no thread) must not end the only thread that accepts
                if (state != STARTED) {
                    break;
                }
                failures++;
                if (failures == 5) {
                    logSafely(Level.WARNING, "accept keeps failing, backing off", e);
                }
                sleepQuietly(acceptBackoff(failures));
                continue;
            }
            accepted.incrementAndGet();
            open.incrementAndGet();
            boolean counted = false;
            try {
                counted = acquireAddress(s.getInetAddress());
                if (counted) {
                    pool.submit(s, b.listener);
                } else {
                    rejectedPerAddress.incrementAndGet();
                    reject(s, b.listener, false);
                }
            } catch (Throwable e) {
                // submit() and reject() throw only before they took the connection over
                logSafely(Level.SEVERE, "connection dropped", e);
                discard(s, counted);
            }
        }
    }

    /** Undoes the accounting of an accepted socket and closes it. */
    private void discard(Socket s, boolean addressCounted) {
        InetAddress address = s.getInetAddress(); // null once closed on Android 5.0-6.0
        open.decrementAndGet();
        if (addressCounted) {
            releaseAddress(address);
        }
        closeQuietly(s);
    }

    /** Logs where a failing logger must not break the server's own threads. */
    void logSafely(Level level, String message, Throwable error) {
        try {
            if (log.isLoggable(level)) {
                log.log(level, message, error);
            }
        } catch (Throwable ignored) {
            // nowhere left to report
        }
    }

    /** Backoff after {@code failures} consecutive accept failures: 10 ms doubling up to 1 s. */
    static long acceptBackoff(int failures) {
        return Math.min(1000, 10L << Math.min(failures - 1, 7));
    }

    private boolean acquireAddress(InetAddress address) {
        return perAddress.acquire(address, config.maxConnectionsPerAddress);
    }

    void releaseAddress(InetAddress address) {
        perAddress.release(address);
    }

    /** Takes one of the address's upgraded connections. @return false if it has them all */
    boolean acquireUpgrade(InetAddress address) {
        return upgradedPerAddress.acquire(address, config.getMaxUpgradedConnectionsPerAddress());
    }

    void releaseUpgrade(InetAddress address) {
        upgradedPerAddress.release(address);
    }

    /**
     * Refuses a socket without a worker: plain listeners get a prebuilt 503, TLS listeners a bare close (the acceptor
     * must not block on a handshake). The socket then lingers on the watchdog so the 503 is not reset.
     */
    void reject(Socket s, ServerConfig.Listener listener, boolean addressCounted) {
        open.decrementAndGet();
        if (addressCounted) {
            releaseAddress(s.getInetAddress());
        }
        try {
            if (listener.tls == null) {
                OutputStream out = s.getOutputStream();
                out.write(ErrorResponses.serviceUnavailable());
                socketWrites.incrementAndGet();
            }
            // TLS: no handshake, so no 503; still FIN and drain, or the unread ClientHello turns the close into a reset.
            s.shutdownOutput();
            synchronized (lingering) {
                if (lingering.size() < config.getMaxConnections()) {
                    lingering.add(new Lingering(s, MonotonicClock.millis() + config.getLingerTimeout()));
                    return;
                }
            }
        } catch (IOException | RuntimeException | Error e) {
            // closed below
        }
        closeQuietly(s); // also under a flood: lose the graceful 503 rather than memory and descriptors
    }

    // ---------------------------------------------------------------- connections

    /** Runs one connection on the current worker thread. */
    void runConnection(Socket socket, ServerConfig.Listener listener, WorkerPool.Worker worker) {
        InetAddress address = socket.getInetAddress(); // Android 5.0-6.0 returns null once the socket is closed
        try {
            Connection c = new Connection(this, socket, listener, worker);
            registry.add(c);
            try {
                c.run();
            } finally {
                registry.remove(c);
            }
        } finally {
            closeQuietly(socket);
            releaseAddress(address);
            open.decrementAndGet();
        }
    }

    /** Idle time before a keep-alive connection may be closed to make room for a queued one. */
    static final long MIN_EVICTABLE_IDLE_MS = 250;

    /** The same for a connection that never sent a byte: clients send the first request at once. */
    static final long MIN_EVICTABLE_SILENT_MS = 2000;

    /** Closes the idle connection that has waited longest, to free its worker for a queued socket. */
    boolean evictOneIdle() {
        long now = MonotonicClock.millis();
        Connection oldest = null;
        for (Connection c : registry) {
            // A connection idle only briefly is likely between requests of a burst, so closing it would race the next
            // request; the watchdog retries once it has idled long enough. A fresh one may be about to send its first
            // request and gets longer, but silent connections must not hold every worker.
            if (c.phase.get() == Connection.IDLE
                    && now - c.phaseSince >= (c.requestCount > 0 ? MIN_EVICTABLE_IDLE_MS : MIN_EVICTABLE_SILENT_MS)
                    && (oldest == null || c.phaseSince < oldest.phaseSince) && !c.hasPendingInput()) {
                oldest = c;
            }
        }
        if (oldest != null && oldest.phase.compareAndSet(Connection.IDLE, Connection.CLOSING)) {
            evictions.incrementAndGet();
            oldest.closeIdle();
            return true;
        }
        return false;
    }

    int busyWorkers() {
        int n = 0;
        for (Connection c : registry) {
            if (Connection.isBusy(c.phase.get())) {
                n++;
            }
        }
        return n;
    }

    // ---------------------------------------------------------------- watchdog

    void watchdogLoop() {
        while (state != STOPPED) {
            try {
                watchdogTick(MonotonicClock.millis());
            } catch (Throwable e) { // without this thread no write timeout or queue expiry works
                logSafely(Level.WARNING, "watchdog error", e);
            }
            synchronized (stateLock) {
                if (state == STOPPED) {
                    break;
                }
                try {
                    stateLock.wait(500);
                } catch (InterruptedException e) {
                    break;
                }
            }
        }
        synchronized (lingering) {
            for (Lingering l : lingering) {
                closeQuietly(l.socket);
            }
            lingering.clear();
        }
    }

    void watchdogTick(long now) {
        int busy = 0;
        int reducedIdle = config.getIdleTimeoutUnderLoad();
        for (Connection c : registry) {
            int p = c.phase.get();
            if (Connection.isBusy(p)) {
                busy++;
            }
            if (c.abortOverdueIo(now)) {
                continue;
            }
            if (p == Connection.READING_HEADERS && now - c.phaseSince > config.getHeaderTimeout() + 2000L
                    || p == Connection.HANDSHAKING && now - c.phaseSince > c.listener.tls.getHandshakeTimeout() + 2000L) {
                c.abortSocket();
            } else if (p == Connection.IDLE && underLoad && now - c.phaseSince > reducedIdle
                    && c.phase.compareAndSet(Connection.IDLE, Connection.CLOSING)) {
                idleTimeouts.incrementAndGet();
                c.closeIdle();
            } else {
                c.closeIfGraceOver(now);
            }
        }
        // Adaptive idle timeout with hysteresis: above 75% busy shorten, below 60% restore.
        if (!underLoad && busy * 4L > config.getMaxWorkers() * 3L) {
            underLoad = true;
        } else if (underLoad && busy * 5L < config.getMaxWorkers() * 3L) {
            underLoad = false;
        }
        pool.expireQueued(now);
        for (int n = pool.queued(); n > 0 && evictOneIdle(); n--) {
            // one idle connection per queued one
        }
        synchronized (lingering) {
            for (Iterator<Lingering> it = lingering.iterator(); it.hasNext();) {
                Lingering l = it.next();
                if (!l.discardAvailable() || now >= l.deadline) { // drain once more before the deadline close
                    closeQuietly(l.socket);
                    it.remove();
                }
            }
        }
    }

    private static final class Lingering {

        final Socket socket;

        final long deadline;

        Lingering(Socket socket, long deadline) {
            this.socket = socket;
            this.deadline = deadline;
        }

        /** Reads only what is available, so the watchdog never blocks. @return false on error */
        boolean discardAvailable() {
            try {
                InputStream in = socket.getInputStream();
                int n;
                byte[] scratch = null;
                while ((n = in.available()) > 0) {
                    if (scratch == null) {
                        scratch = new byte[Math.min(n, 4096)];
                    }
                    if (in.read(scratch, 0, Math.min(n, scratch.length)) < 0) {
                        return false;
                    }
                }
                return true;
            } catch (IOException e) {
                return false;
            }
        }
    }

    // ---------------------------------------------------------------- stop

    /** How long upgraded connections may take to send their goodbye, even without a grace period. */
    private static final long STOP_NOTICE_MS = 200;

    private static void joinAll(List<Thread> threads, long deadline) {
        try {
            for (Thread t : threads) {
                t.join(Math.max(1, deadline - MonotonicClock.millis()));
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /**
     * Stops: no new connections, idle connections and event streams closed at once, in-flight requests get
     * {@code graceMillis}, then remaining sockets are closed and workers interrupted.
     *
     * @param graceMillis grace period
     */
    public void stop(long graceMillis) {
        synchronized (stateLock) {
            if (state != STARTED) {
                return;
            }
            state = STOPPING;
        }
        for (Bound b : bound) {
            closeQuietly(b.socket);
        }
        pool.shutdown();
        long deadline = MonotonicClock.millis() + Math.min(graceMillis, Long.MAX_VALUE / 2);
        List<Thread> notifiers = new ArrayList<Thread>();
        for (final Connection c : registry) {
            if (c.upgraded == null) {
                c.onServerStopping();
                continue;
            }
            // The stop callback may block on a peer that does not read; that must not use up the others' grace.
            try {
                Thread t = stopThreads.newThread(new Runnable() {

                    @Override
                    public void run() {
                        c.onServerStopping();
                    }
                });
                t.start();
                notifiers.add(t);
            } catch (OutOfMemoryError e) {
                c.abortSocket(); // no thread for a graceful close; the server must still stop
            }
        }
        joinAll(notifiers, Math.max(deadline, MonotonicClock.millis() + STOP_NOTICE_MS));
        while (!registry.isEmpty() && MonotonicClock.millis() < deadline) {
            sleepQuietly(10);
            long now = MonotonicClock.millis();
            for (Connection c : registry) {
                if (c.phase.get() == Connection.IDLE) {
                    c.onServerStopping();
                } else {
                    c.closeIfGraceOver(now);
                }
            }
        }
        for (Connection c : registry) {
            c.abortSocket();
        }
        pool.interruptAll();
        try {
            for (Bound b : bound) {
                if (b.acceptor != null) {
                    b.acceptor.join(1000);
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        workersLeftAfterStop = pool.awaitWorkers(500);
        if (workersLeftAfterStop > 0 && log.isLoggable(Level.WARNING)) {
            log.log(Level.WARNING, workersLeftAfterStop + " worker threads still running after stop", null);
        }
        synchronized (stateLock) {
            state = STOPPED;
            stateLock.notifyAll();
        }
    }

    /**
     * @param millis how long to wait
     * @return true once stopped
     * @throws InterruptedException if interrupted
     */
    public boolean awaitTermination(long millis) throws InterruptedException {
        long deadline = MonotonicClock.millis() + millis;
        synchronized (stateLock) {
            while (state != STOPPED) {
                long left = deadline - MonotonicClock.millis();
                if (left <= 0) {
                    return false;
                }
                stateLock.wait(left);
            }
            return true;
        }
    }

    /** Called after the worker limits changed at runtime. */
    public void limitsChanged() {
        pool.limitsChanged();
    }

    /** @return a snapshot of the counters */
    public ServerStats getStats() {
        return new ServerStats(accepted.get(), open.get(), pool.queued(), busyWorkers(), pool.threadCount(),
                requests.get(), rejectedOverCapacity.get(), rejectedPerAddress.get(), idleTimeouts.get(),
                headerTimeouts.get(), bodyReadTimeouts.get(), writeTimeouts.get(), evictions.get(),
                workersLeftAfterStop, eventStreams.get(), slowConsumerCloses.get(), upgraded.get(), socketWrites.get());
    }

    // ---------------------------------------------------------------- helpers

    static void closeQuietly(java.io.Closeable c) {
        if (c != null) {
            try {
                c.close();
            } catch (IOException ignored) {
                // nothing left to do
            }
        }
    }

    static void sleepQuietly(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** Names worker threads {@code tinyhttpd-worker-n} and passes the configured stack size. */
    /** Threads that run the stop callbacks of upgraded connections; replaced in tests. */
    ThreadFactory stopThreads = new ThreadFactory() {

        @Override
        public Thread newThread(Runnable r) {
            Thread t = new Thread(r, "tinyhttpd-stop");
            t.setDaemon(true);
            return t;
        }
    };

    static final class DefaultThreadFactory implements ThreadFactory {

        private final AtomicInteger counter = new AtomicInteger();

        private final ServerConfig config;

        private final TinyLog log;

        DefaultThreadFactory(ServerConfig config, TinyLog log) {
            this.config = config;
            this.log = log;
        }

        @Override
        public Thread newThread(Runnable r) {
            Thread t = new Thread(null, r, "tinyhttpd-worker-" + counter.incrementAndGet(), config.workerStackBytes);
            t.setDaemon(config.daemon);
            t.setUncaughtExceptionHandler(new Thread.UncaughtExceptionHandler() {

                @Override
                public void uncaughtException(Thread thread, Throwable e) {
                    log.log(Level.SEVERE, "uncaught exception in " + thread.getName(), e);
                }
            });
            return t;
        }
    }
}
