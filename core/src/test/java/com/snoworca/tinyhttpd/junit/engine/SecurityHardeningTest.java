package com.snoworca.tinyhttpd.junit.engine;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.logging.Level;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;

import org.junit.Test;

import com.snoworca.tinyhttpd.http.FileResponses;
import com.snoworca.tinyhttpd.http.HttpException;
import com.snoworca.tinyhttpd.http.UpgradedConnection;
import com.snoworca.tinyhttpd.http.filter.AccessLogFilter;
import com.snoworca.tinyhttpd.http.filter.ForwardedHeadersFilter;
import com.snoworca.tinyhttpd.http.filter.GzipFilter;
import com.snoworca.tinyhttpd.log.TinyLog;
import com.snoworca.tinyhttpd.testing.RawConnection;
import com.snoworca.tinyhttpd.testing.RawConnection.RawResponse;
import com.snoworca.tinyhttpd.testing.TestServers;
import com.snoworca.tinyhttpd.testing.TestTls;

/** Regressions for the informational findings of the 2026-12-30 audit (SA-nn). */
public class SecurityHardeningTest extends EngineTestBase {

    private RawResponse get(String path, String headers) throws IOException {
        try (RawConnection c = connect()) {
            c.send("GET " + path + " HTTP/1.1\r\nHost: x\r\nConnection: close\r\n" + headers + "\r\n");
            return c.read();
        }
    }

    // ------------------------------------------------------------------ silent connections (AUD-08)

    @Test
    public void aud08_silentConnectionsDoNotHoldEveryWorker() throws Exception {
        routes.put("/", (req, res) -> text(res, "ok"));
        start(TestServers.builder().maxWorkers(2).maxConnections(10).idleTimeout(20000).queueWaitTimeout(8000));
        try (RawConnection a = connect(); RawConnection b = connect()) {
            Thread.sleep(300);
            assertEquals("ok", get("/", "").body);
        }
    }

    // ------------------------------------------------------------------ SA-16, SA-17, SA-30

    @Test
    public void sa16_forwardedHostAllowlist() throws Exception {
        routes.put("/", (req, res) -> text(res, req.getServerName()));
        start(TestServers.builder().filter(new ForwardedHeadersFilter("127.0.0.1").allowedHosts("nas.example")));
        assertEquals("nas.example", get("/", "X-Forwarded-Host: nas.example:8443\r\n").body);
        assertEquals("[::1]", get("/", "X-Forwarded-Host: [::1]:8443\r\n").body);
        assertEquals(421, get("/", "X-Forwarded-Host: evil.example\r\n").status());
        assertEquals(421, get("/", "X-Forwarded-Host: evil.example, nas.example\r\n").status());
        assertEquals("x", get("/", "").body);
    }

    @Test
    public void sa16_serverAllowlistAlsoChecksForwardedHosts() throws Exception {
        routes.put("/", (req, res) -> text(res, req.getServerName()));
        hostCheck = true;
        start(TestServers.builder().allowedHosts("x", "nas.example").filter(new ForwardedHeadersFilter("127.0.0.1")));
        assertEquals("nas.example", get("/", "X-Forwarded-Host: nas.example:8443\r\n").body);
        assertEquals("192.168.0.2", get("/", "X-Forwarded-Host: 192.168.0.2\r\n").body);
        assertEquals(421, get("/", "X-Forwarded-Host: evil.example\r\n").status());
        assertEquals("x", get("/", "").body);
    }

    @Test
    public void sa16_filterAllowlistReplacesTheServers() throws Exception {
        routes.put("/", (req, res) -> text(res, req.getServerName()));
        hostCheck = true;
        start(TestServers.builder().allowedHosts("x", "lan.example")
                .filter(new ForwardedHeadersFilter("127.0.0.1").allowedHosts("nas.example")));
        assertEquals("nas.example", get("/", "X-Forwarded-Host: nas.example\r\n").body);
        assertEquals(421, get("/", "X-Forwarded-Host: lan.example\r\n").status());
    }

    @Test
    public void sa16_forwardedHostsAreFreeWithoutHostCheckOrTrust() throws Exception {
        routes.put("/", (req, res) -> text(res, req.getServerName()));
        start(TestServers.builder().filter(new ForwardedHeadersFilter("127.0.0.1"))); // hostCheck is off here
        assertEquals("any.example", get("/", "X-Forwarded-Host: any.example\r\n").body);
        server.stop(100);
        hostCheck = true;
        start(TestServers.builder().allowedHosts("x").filter(new ForwardedHeadersFilter("10.0.0.1")));
        assertEquals("ignored from an untrusted peer", "x", get("/", "X-Forwarded-Host: any.example\r\n").body);
    }

    @Test
    public void sa17_forwardedAddressesMayHavePortsAndBrackets() throws Exception {
        routes.put("/", (req, res) -> text(res, req.getRemoteAddr()));
        start(TestServers.builder().filter(new ForwardedHeadersFilter("127.0.0.1")));
        assertEquals("1.2.3.4", get("/", "X-Forwarded-For: 1.2.3.4:5678\r\n").body);
        assertEquals("2001:db8::1", get("/", "X-Forwarded-For: [2001:db8::1]:443\r\n").body);
        assertEquals("2001:db8::1", get("/", "X-Forwarded-For: [2001:db8::1]\r\n").body);
        assertEquals("127.0.0.1", get("/", "X-Forwarded-For: 1.2.3.4:5:6 x\r\n").body);
        assertEquals("a trusted hop with a port", "1.2.3.4",
                get("/", "X-Forwarded-For: 1.2.3.4:5678, 127.0.0.1:4444\r\n").body);
    }

    @Test
    public void sa30_firstForwardedProtoWins() throws Exception {
        routes.put("/", (req, res) -> text(res, req.getScheme() + " " + req.isSecure()));
        start(TestServers.builder().filter(new ForwardedHeadersFilter("127.0.0.1")));
        assertEquals("https true", get("/", "X-Forwarded-Proto: https, http\r\n").body);
        assertEquals("http false", get("/", "X-Forwarded-Proto: gopher\r\n").body);
    }

    @Test
    public void sa17_sa34_accessLogCannotBeForgedAndMayOmitQueries() throws Exception {
        final List<String> lines = new CopyOnWriteArrayList<String>();
        TinyLog sink = new TinyLog() {

            @Override
            public boolean isLoggable(Level level) {
                return true;
            }

            @Override
            public void log(Level level, String message, Throwable error) {
                lines.add(message);
            }
        };
        routes.put("*", (req, res) -> text(res, "ok"));
        AccessLogFilter log = new AccessLogFilter(sink, Level.INFO);
        start(TestServers.builder().filter(log));
        get("/a\"b?token=\"s", "");
        log.logQuery(false);
        get("/a?token=s", "");
        assertTrue(lines.get(0), lines.get(0).contains(" \"GET /a%22b?token=%22s HTTP/1.1\" 200 2 "));
        assertTrue(lines.get(1), lines.get(1).contains(" \"GET /a HTTP/1.1\" 200 2 "));
    }

    // ------------------------------------------------------------------ SA-26, SA-27

    @Test
    public void sa26_chunkExtensionsAreBounded() throws Exception {
        routes.put("/", (req, res) -> {
            long n = 0;
            byte[] b = new byte[8192];
            for (int r; (r = req.getInputStream().read(b)) >= 0;) {
                n += r;
            }
            text(res, "" + n);
        });
        start();
        String head = "POST / HTTP/1.1\r\nHost: x\r\nConnection: close\r\nTransfer-Encoding: chunked\r\n\r\n";
        StringBuilder padded = new StringBuilder(head);
        for (int i = 0; i < 100; i++) {
            padded.append("1;").append(repeat('p', 900)).append("\r\nx\r\n");
        }
        try (RawConnection c = connect()) {
            c.send(padded + "0\r\n\r\n");
            assertEquals(400, c.read().status());
        }
        StringBuilder signed = new StringBuilder(head); // like aws-chunked: 86 bytes for each 8 KB
        for (int i = 0; i < 400; i++) {
            signed.append("2000;chunk-signature=").append(repeat('a', 64)).append("\r\n").append(repeat('x', 8192))
                    .append("\r\n");
        }
        try (RawConnection c = connect()) {
            c.send(signed + "0\r\n\r\n");
            assertEquals("" + 400 * 8192, c.read().body);
        }
    }

    private void slowReader(int rate, long pauseMillis, boolean cut) throws Exception {
        routes.put("/", (req, res) -> {
            byte[] b = new byte[64 * 1024];
            for (int i = 0; i < 400; i++) {
                res.getOutputStream().write(b);
            }
        });
        start(TestServers.builder().minResponseRate(rate));
        long left = 400L * 64 * 1024;
        try (RawConnection c = connect(8192)) {
            c.send("GET / HTTP/1.0\r\nHost: x\r\n\r\n");
            InputStream in = c.input();
            byte[] b = new byte[2048];
            long end = System.currentTimeMillis() + 9000;
            while (System.currentTimeMillis() < end && server.getStats().writeTimeouts == 0) {
                left -= Math.max(0, in.read(b));
                Thread.sleep(pauseMillis);
            }
            assertEquals("writeTimeouts, " + left + " left", cut ? 1 : 0, server.getStats().writeTimeouts);
        }
    }

    @Test
    public void sa27_slowReaderIsCut() throws Exception {
        slowReader(1 << 20, 20, true);
    }

    @Test
    public void sa27_zeroTurnsItOff() throws Exception {
        slowReader(0, 20, false);
    }

    @Test
    public void sa27_defaultRateToleratesAPausedDownload() throws Exception {
        final int size = 16 * 1024 * 1024;
        routes.put("/", (req, res) -> {
            byte[] b = new byte[64 * 1024];
            for (int i = 0; i < size / b.length; i++) {
                res.getOutputStream().write(b);
            }
        });
        start(TestServers.builder());
        assertEquals(240, server.getConfig().getMinResponseRate());
        try (RawConnection c = connect(8192)) {
            c.send("GET / HTTP/1.0\r\nHost: x\r\n\r\n");
            InputStream in = c.input();
            long got = Math.max(0, in.read(new byte[1024]));
            Thread.sleep(8000); // longer than the 5 s of blocked writes that are free
            byte[] b = new byte[64 * 1024];
            for (int n; (n = in.read(b)) >= 0;) {
                got += n;
            }
            assertTrue("got " + got, got > size);
            assertEquals(0, server.getStats().writeTimeouts);
        }
    }

    // ------------------------------------------------------------------ SA-32, SA-34

    @Test
    public void sa32_errorsAfterCompressionStartedArePlain() throws Exception {
        String big = repeat('a', 3000);
        routes.put("/throw", (req, res) -> {
            text(res, big);
            throw new HttpException(409, "conflict");
        });
        routes.put("/error", (req, res) -> {
            text(res, big);
            res.sendError(409, "conflict");
        });
        routes.put("/redirect", (req, res) -> {
            text(res, big);
            res.sendRedirect("/x");
        });
        routes.put("/reset", (req, res) -> {
            text(res, big);
            res.reset();
            text(res, "short");
        });
        routes.put("/etag", (req, res) -> {
            res.setHeader("ETag", "\"e\"");
            text(res, big);
            res.resetBuffer();
            res.getOutputStream().write('s');
        });
        routes.put("/again", (req, res) -> {
            text(res, big);
            res.resetBuffer();
            text(res, big);
        });
        start(TestServers.builder().filter(new GzipFilter(1)));
        String gzip = "Accept-Encoding: gzip\r\n";
        for (int i = 0; i < 2; i++) { // twice: the one compression slot must come back
            for (String path : new String[] {"/throw", "/error"}) {
                RawResponse r = get(path, gzip);
                assertEquals(path, 409, r.status());
                assertNull(path, r.header("content-encoding"));
                assertTrue(path, r.body.contains("conflict"));
            }
            assertNull(get("/redirect", gzip).header("content-encoding"));
            RawResponse reset = get("/reset", gzip);
            assertNull(reset.header("content-encoding"));
            assertEquals("short", reset.body);
            RawResponse etag = get("/etag", gzip);
            assertEquals("\"e\"", etag.header("etag"));
            assertEquals("s", etag.body);
            assertEquals("gzip", get("/again", gzip).header("content-encoding"));
        }
    }

    @Test
    public void sa34_missingFileIs404() throws Exception {
        File missing = new File("no-such-file");
        routes.put("/", (req, res) -> FileResponses.serve(req, res, missing, null));
        start();
        assertEquals(404, get("/", "").status());
        assertEquals(404, get("/", "If-None-Match: *\r\n").status());
    }

    // ------------------------------------------------------------------ SA-36, and the read deadline's other side

    @Test
    public void sa36_renegotiationClosesTheConnection() throws Exception {
        tls = true;
        routes.put("/", (req, res) -> text(res, "ok"));
        start();
        SSLContext context = TestTls.client();
        try (SSLSocket s = (SSLSocket) context.getSocketFactory().createSocket("127.0.0.1", port)) {
            s.setEnabledProtocols(new String[] {"TLSv1.2"});
            s.setSoTimeout(5000);
            byte[] request = "GET / HTTP/1.1\r\nHost: x\r\n\r\n".getBytes("US-ASCII");
            s.getOutputStream().write(request);
            assertTrue(s.getInputStream().read() >= 0);
            boolean closed = false;
            try {
                for (int i = 0; i < 20 && !closed; i++) {
                    s.startHandshake();
                    s.getOutputStream().write(request);
                    byte[] b = new byte[4096];
                    closed = s.getInputStream().read(b) < 0;
                    Thread.sleep(50);
                }
            } catch (IOException e) {
                closed = !(e instanceof java.net.SocketTimeoutException);
            }
            assertTrue("renegotiated 20 times", closed);
        }
    }

    @Test
    public void sa02_slowButSteadyTlsUploadIsNotCut() throws Exception {
        tls = true;
        echoLength();
        start(TestServers.builder().bodyReadTimeout(500));
        try (RawConnection c = connect()) {
            c.send("POST / HTTP/1.1\r\nHost: x\r\nContent-Length: 20\r\n\r\n");
            for (int i = 0; i < 20; i++) {
                Thread.sleep(200);
                c.send("x");
            }
            assertEquals("20", c.read().body);
        }
    }

    @Test
    public void sa02_partialTlsRecordDoesNotHoldAnIdleConnection() throws Exception {
        tls = true;
        start(TestServers.builder().idleTimeout(500));
        try (Socket raw = new Socket("127.0.0.1", port)) {
            SSLSocket s = (SSLSocket) TestTls.socketFactory().createSocket(raw, "localhost", port, false);
            s.startHandshake();
            boolean closed = false;
            try {
                raw.getOutputStream().write(new byte[] {23, 3, 3, 64, 0});
                for (int i = 0; i < 60; i++) {
                    Thread.sleep(100);
                    raw.getOutputStream().write(1);
                }
            } catch (IOException e) {
                closed = true;
            }
            assertTrue(closed);
        }
        assertFalse(server.getStats().openConnections > 0);
    }

    /** The body starts plain because the slot is taken, and is compressed after resetBuffer(). */
    @Test
    public void sa32_plainLengthIsNotKeptForACompressedBody() throws Exception {
        CountDownLatch slotTaken = new CountDownLatch(1);
        CountDownLatch slotFree = new CountDownLatch(1);
        CountDownLatch startedPlain = new CountDownLatch(1);
        CountDownLatch goOn = new CountDownLatch(1);
        byte[] body = repeat('a', 5000).getBytes("US-ASCII");
        routes.put("/hold", (req, res) -> {
            res.setContentType("text/plain");
            res.getOutputStream().write(body);
            slotTaken.countDown();
            await(slotFree);
        });
        routes.put("/reset", (req, res) -> {
            res.setContentType("text/plain");
            res.setContentLengthLong(body.length);
            res.getOutputStream().write(body, 0, 2000);
            startedPlain.countDown();
            await(goOn);
            res.resetBuffer();
            res.getOutputStream().write(body);
        });
        start(TestServers.builder().filter(new GzipFilter(1)));
        String head = " HTTP/1.1\r\nHost: x\r\nAccept-Encoding: gzip\r\n\r\n";
        try (RawConnection holder = connect(); RawConnection c = connect()) {
            holder.send("GET /hold" + head);
            await(slotTaken);
            c.send("GET /reset" + head);
            await(startedPlain);
            slotFree.countDown();
            assertEquals(200, holder.read().status());
            Thread.sleep(200);
            goOn.countDown();
            RawResponse r = c.read(); // a wrong length makes this wait for bytes that never come
            assertEquals("gzip", r.header("content-encoding"));
            String length = r.header("content-length");
            assertTrue(length, length == null || Integer.parseInt(length) < 1000);
        }
    }

    private static void await(CountDownLatch latch) throws IOException {
        try {
            assertTrue(latch.await(10, TimeUnit.SECONDS));
        } catch (InterruptedException e) {
            throw new IOException(e);
        }
    }

    /** One 16 KB record takes longer than bodyReadTimeout to arrive, but bytes keep coming. */
    @Test
    public void sa02_slowTlsRecordIsNotCut() throws Exception {
        tls = true;
        echoLength();
        start(TestServers.builder().bodyReadTimeout(1000));
        try (ServerSocket relay = new ServerSocket(0); Socket up = new Socket("127.0.0.1", port)) {
            AtomicBoolean slow = new AtomicBoolean();
            Thread t = new Thread(() -> {
                try (Socket down = relay.accept()) {
                    Thread back = new Thread(() -> copy(up, down, 8192, null));
                    back.setDaemon(true);
                    back.start();
                    copy(down, up, 400, slow);
                } catch (IOException e) {
                    // the test is over
                }
            });
            t.setDaemon(true);
            t.start();
            SSLSocket s = (SSLSocket) TestTls.socketFactory().createSocket("127.0.0.1", relay.getLocalPort());
            s.setSoTimeout(15000);
            s.startHandshake();
            slow.set(true); // 4 KB/s
            s.getOutputStream().write("POST / HTTP/1.1\r\nHost: x\r\nContent-Length: 16000\r\n\r\n".getBytes("US-ASCII"));
            s.getOutputStream().write(new byte[16000]);
            byte[] b = new byte[4096];
            int n = s.getInputStream().read(b);
            assertTrue("cut off", n > 0);
            assertTrue(new String(b, 0, n, "US-ASCII").startsWith("HTTP/1.1 200"));
        }
    }

    private static void copy(Socket from, Socket to, int piece, AtomicBoolean slow) {
        byte[] b = new byte[piece];
        try {
            for (int n; (n = from.getInputStream().read(b)) > 0;) {
                to.getOutputStream().write(b, 0, n);
                if (slow != null && slow.get()) {
                    Thread.sleep(100);
                }
            }
        } catch (IOException | InterruptedException e) {
            // the test is over
        }
    }

    private void echoLength() {
        routes.put("/", (req, res) -> {
            int n = 0;
            while (req.getInputStream().read() >= 0) {
                n++;
            }
            text(res, "" + n);
        });
    }

    @Test
    public void readTimeoutSetByAnotherThreadDoesNotCloseTheConnection() throws Exception {
        BlockingQueue<Object> events = new LinkedBlockingQueue<Object>();
        routes.put("/", (req, res) -> {
            UpgradedConnection u = res.upgrade("x");
            u.setReadTimeout(3000);
            events.add(u);
            try {
                u.getInputStream().read();
            } catch (SocketTimeoutException e) {
                u.getOutputStream().write('p');
                events.add("alive");
            }
        });
        start();
        try (RawConnection c = connect()) {
            c.send("GET / HTTP/1.1\r\nHost: x\r\n\r\n");
            UpgradedConnection u = (UpgradedConnection) events.take();
            Thread.sleep(200);
            u.setReadTimeout(500);
            assertEquals("alive", events.poll(6, TimeUnit.SECONDS));
        }
    }

    @Test
    public void closeAfterEndsAReadInProgress() throws Exception {
        BlockingQueue<Object> events = new LinkedBlockingQueue<Object>();
        routes.put("/", (req, res) -> {
            UpgradedConnection u = res.upgrade("x");
            u.setReadTimeout(60000);
            events.add(u);
            try {
                u.getInputStream().read();
            } catch (SocketTimeoutException e) {
                events.add("timeout");
            }
        });
        start();
        try (RawConnection c = connect()) {
            c.send("GET / HTTP/1.1\r\nHost: x\r\n\r\n");
            UpgradedConnection u = (UpgradedConnection) events.take();
            Thread.sleep(200);
            u.closeAfter(300);
            assertEquals("timeout", events.poll(5, TimeUnit.SECONDS));
        }
    }

    @Test
    public void writeTimeoutChangeAppliesToOpenConnections() throws Exception {
        routes.put("/", (req, res) -> text(res, "ok"));
        routes.put("/big", (req, res) -> res.getOutputStream().write(new byte[20 << 20]));
        start(TestServers.builder().writeTimeout(60000));
        try (RawConnection c = new RawConnection(port, 8192)) {
            c.send("GET / HTTP/1.1\r\nHost: x\r\n\r\n");
            assertEquals(200, c.read().status());
            server.setWriteTimeout(500);
            c.send("GET /big HTTP/1.1\r\nHost: x\r\n\r\n");
            for (int i = 0; i < 80 && server.getStats().writeTimeouts == 0; i++) {
                Thread.sleep(50);
            }
            assertEquals(1, server.getStats().writeTimeouts);
        }
    }
}
