package com.snoworca.tinyhttpd.server;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketAddress;
import java.net.SocketException;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Level;

import org.junit.After;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.Timeout;

import com.snoworca.tinyhttpd.ServerConfig;
import com.snoworca.tinyhttpd.TinyHttpd;
import com.snoworca.tinyhttpd.log.TinyLog;
import com.snoworca.tinyhttpd.testing.RawConnection;
import com.snoworca.tinyhttpd.testing.TestServers;

/** SA-01 and SA-03: counters and threads survive old Android sockets and Errors. */
public class EngineResilienceTest {

    private static final String GET = "GET / HTTP/1.1\r\nHost: x\r\nConnection: close\r\n\r\n";

    @Rule
    public Timeout timeout = Timeout.seconds(30);

    private HttpServer server;

    @After
    public void stop() {
        if (server != null) {
            server.stop(100);
        }
    }

    private static TinyHttpd.Builder builder() {
        return TestServers.builder().port(0).hostCheck(false).handler((req, res) -> {
            res.getWriter().write("ok " + req.getRemoteAddr());
            res.flushBuffer();
        });
    }

    private int get() throws IOException {
        try (RawConnection c = new RawConnection(server.getPort(0))) {
            c.send(GET);
            return c.read().status();
        }
    }

    /** A socket like Android 5.0-6.0's, whose getInetAddress() is null once closed. */
    private static final class OldAndroidSocket extends Socket {

        private final Socket real;

        private volatile boolean closed;

        OldAndroidSocket(Socket real) {
            this.real = real;
        }

        @Override
        public InetAddress getInetAddress() {
            return closed ? null : real.getInetAddress();
        }

        @Override
        public SocketAddress getRemoteSocketAddress() {
            return closed ? null : real.getRemoteSocketAddress();
        }

        @Override
        public synchronized void close() throws IOException {
            closed = true;
            real.close();
        }

        @Override
        public InputStream getInputStream() throws IOException {
            return real.getInputStream();
        }

        @Override
        public OutputStream getOutputStream() throws IOException {
            return real.getOutputStream();
        }

        @Override
        public void setTcpNoDelay(boolean on) throws SocketException {
            real.setTcpNoDelay(on);
        }

        @Override
        public synchronized void setSoTimeout(int millis) throws SocketException {
            real.setSoTimeout(millis);
        }

        @Override
        public void shutdownOutput() throws IOException {
            real.shutdownOutput();
        }

        @Override
        public void shutdownInput() throws IOException {
            real.shutdownInput();
        }
    }

    @Test
    public void sa01_addressIsReleasedWhenAClosedSocketForgetsIt() throws Exception {
        ServerConfig config = builder().maxConnectionsPerAddress(3).build().getConfig();
        server = new HttpServer(config, l -> new ServerSocket(0, 50, l.bindAddress) {

            @Override
            public Socket accept() throws IOException {
                return new OldAndroidSocket(super.accept());
            }
        });
        server.start();
        for (int i = 0; i < 10; i++) {
            assertEquals("connection " + (i + 1), 200, get());
            awaitNoOpenConnections();
        }
    }

    private void awaitNoOpenConnections() throws InterruptedException {
        while (server.open.get() > 0) {
            Thread.sleep(5);
        }
    }

    @Test
    public void sa03_acceptorSurvivesAFailedThreadStart() throws Exception {
        final AtomicInteger failures = new AtomicInteger(3);
        ThreadFactory factory = r -> new Thread(r) {

            {
                setDaemon(true);
            }

            @Override
            public synchronized void start() {
                if (failures.getAndDecrement() > 0) {
                    throw new OutOfMemoryError("unable to create native thread (simulated)");
                }
                super.start();
            }
        };
        server = new HttpServer(builder().maxWorkers(2).maxConnections(2).threadFactory(factory).build().getConfig());
        server.start();
        for (int i = 0; i < 3; i++) {
            assertEquals("no thread: refused, not dropped", 503, get());
        }
        for (int i = 0; i < 5; i++) {
            assertEquals("recovered", 200, get());
        }
        awaitNoOpenConnections();
    }

    @Test
    public void sa03_acceptorSurvivesAnErrorFromAccept() throws Exception {
        final AtomicInteger failures = new AtomicInteger(2);
        server = new HttpServer(builder().build().getConfig(), l -> new ServerSocket(0, 50, l.bindAddress) {

            @Override
            public Socket accept() throws IOException {
                if (failures.getAndDecrement() > 0) {
                    throw new OutOfMemoryError("simulated");
                }
                return super.accept();
            }
        });
        server.start();
        assertEquals(200, get());
    }

    @Test
    public void sa03_failingLoggerDoesNotLeakWorkerSlots() throws Exception {
        TinyLog failing = new TinyLog() {

            @Override
            public boolean isLoggable(Level level) {
                return true;
            }

            @Override
            public void log(Level level, String message, Throwable error) {
                throw new IllegalStateException("log is full");
            }
        };
        server = new HttpServer(builder().maxWorkers(2).maxConnections(2).logger(failing).build().getConfig());
        server.start();
        for (int i = 0; i < 4; i++) {
            try (RawConnection c = new RawConnection(server.getPort(0))) {
                c.send("BAD\r\n\r\n"); // logging the parse error fails
                c.awaitClose(2000);
            }
        }
        assertEquals(200, get());
    }

    @Test
    public void sa03_watchdogSurvivesAnError() throws Exception {
        final AtomicInteger failedTicks = new AtomicInteger();
        TinyLog failing = new TinyLog() {

            @Override
            public boolean isLoggable(Level level) {
                return true;
            }

            @Override
            public void log(Level level, String message, Throwable error) {
                failedTicks.incrementAndGet();
                throw new OutOfMemoryError("simulated");
            }
        };
        server = new HttpServer(builder().logger(failing).build().getConfig());
        // A handshaking connection on a plain listener makes every tick fail, and logging that fails with an Error.
        Connection broken = new Connection(server, new Socket(), server.config.listeners.get(0), null);
        broken.setPhase(Connection.HANDSHAKING);
        broken.phaseSince = 0;
        server.registry.add(broken);
        server.start();
        for (int i = 0; i < 40 && failedTicks.get() < 2; i++) {
            Thread.sleep(50);
        }
        server.registry.remove(broken);
        assertTrue("ticks: " + failedTicks.get(), failedTicks.get() >= 2);
    }

    @Test
    public void stopCompletesWhenNoThreadCanBeStarted() throws Exception {
        server = new HttpServer(TestServers.builder().port(0).hostCheck(false).handler((req, res) -> {
            try {
                res.upgrade("x").getInputStream().read();
            } catch (IOException closed) {
                // the server stopped
            }
        }).build().getConfig());
        server.start();
        server.stopThreads = r -> {
            throw new OutOfMemoryError("simulated");
        };
        try (RawConnection c = new RawConnection(server.getPort(0))) {
            c.send("GET / HTTP/1.1\r\nHost: x\r\n\r\n");
            Thread.sleep(300);
            server.stop(500);
            assertTrue(server.awaitTermination(0));
            assertEquals(0, server.getStats().openConnections);
        }
    }
}
