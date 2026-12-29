package com.snoworca.tinyhttpd.websocket;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.IOException;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import org.junit.After;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.Timeout;

import com.snoworca.tinyhttpd.TinyHttpd;
import com.snoworca.tinyhttpd.http.filter.ForwardedHeadersFilter;
import com.snoworca.tinyhttpd.testing.RawConnection;
import com.snoworca.tinyhttpd.testing.TestServers;

/** Regressions for the 2026-12-30 audit (SA-nn). */
public class WebSocketSecurityTest {

    @Rule
    public Timeout timeout = Timeout.seconds(60);

    private TinyHttpd server;

    private final BlockingQueue<WebSocket> opened = new LinkedBlockingQueue<WebSocket>();

    private final BlockingQueue<String> events = new LinkedBlockingQueue<String>();

    @After
    public void stop() {
        if (server != null) {
            server.stop(0);
        }
    }

    private WebSocketHandler handler() {
        return new WebSocketHandler(handshake -> new WebSocketAdapter() {

            @Override
            public void onOpen(WebSocket ws) {
                opened.add(ws);
            }

            @Override
            public void onText(WebSocket ws, String text) {
                events.add(text);
            }

            @Override
            public void onClose(WebSocket ws, int code, String reason) {
                events.add("close " + code);
            }
        });
    }

    private void start(TinyHttpd.Builder b, WebSocketHandler h) throws IOException {
        server = b.port(0).hostCheck(false).handler(h).build();
        server.start();
    }

    private int handshake(RawConnection c, String extra) throws IOException {
        c.send("GET /ws HTTP/1.1\r\nHost: 127.0.0.1:" + server.getPort() + "\r\nUpgrade: websocket\r\n"
                + "Connection: Upgrade\r\nSec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\nSec-WebSocket-Version: 13\r\n"
                + extra + "\r\n");
        return c.read(true).status();
    }

    private RawConnection open() throws IOException {
        RawConnection c = new RawConnection(server.getPort());
        assertEquals(101, handshake(c, ""));
        return c;
    }

    private static byte[] text(String s) {
        return WebSocketTest.frame(1, s.getBytes(), true, true);
    }

    /** Fills the socket buffers of a peer that does not read, until a send blocks. */
    private Thread blockSender(final WebSocket ws) throws InterruptedException {
        Thread t = new Thread(() -> {
            try {
                while (true) {
                    ws.sendBinary(new byte[512 * 1024]);
                }
            } catch (IOException ended) {
                events.add("send ended");
            }
        });
        t.start();
        Thread.sleep(1000);
        assertTrue(t.isAlive());
        return t;
    }

    @Test
    public void sa05_stopIsNotHeldByAPeerThatDoesNotRead() throws Exception {
        start(TestServers.builder(), handler());
        try (RawConnection stuck = open()) {
            blockSender(opened.take());
            long t = System.nanoTime();
            server.stop(500);
            long ms = (System.nanoTime() - t) / 1000000;
            assertTrue("stop(500) took " + ms + " ms", ms < 2000);
        }
    }

    @Test
    public void sa05_closeIsNotHeldByAPeerThatDoesNotRead() throws Exception {
        start(TestServers.builder(), handler());
        try (RawConnection stuck = open()) {
            WebSocket ws = opened.take();
            Thread sender = blockSender(ws);
            long t = System.nanoTime();
            ws.close(1000, "");
            long ms = (System.nanoTime() - t) / 1000000;
            assertTrue("close took " + ms + " ms", ms < 3000);
            sender.join(3000);
            assertFalse(sender.isAlive());
        }
    }

    @Test
    public void sa05_queuedBroadcastIsNotHeldByAPeerThatDoesNotRead() throws Exception {
        start(TestServers.builder(), handler());
        try (RawConnection stuck = open(); RawConnection healthy = open()) {
            WebSocket a = opened.take();
            WebSocket b = opened.take();
            byte[] message = new byte[50000];
            int dropped = 0;
            for (int i = 0; i < 300; i++) {
                message[0] = (byte) i;
                long t = System.nanoTime();
                try {
                    a.queueBinary(message.clone());
                } catch (IOException slow) {
                    dropped++;
                }
                b.queueBinary(message.clone());
                assertTrue("blocked", System.nanoTime() - t < 1000000000L);
                byte[] got = (byte[]) WebSocketTest.readFrame(healthy)[1];
                assertEquals(message.length, got.length);
                assertEquals((byte) i, got[0]);
            }
            assertTrue("slow peer was kept", dropped > 0);
            assertFalse(a.isOpen());
            assertTrue(b.isOpen());
        }
    }

    @Test
    public void sa05_queueKeepsOrderAndRestartsItsThread() throws Exception {
        start(TestServers.builder(), handler().maxQueuedBytes(1 << 20));
        try (RawConnection c = open()) {
            WebSocket ws = opened.take();
            for (int round = 0; round < 2; round++) {
                for (int i = 0; i < 500; i++) {
                    ws.queueText("m" + i);
                }
                for (int i = 0; i < 500; i++) {
                    assertEquals("m" + i, new String((byte[]) WebSocketTest.readFrame(c)[1]));
                }
                Thread.sleep(round == 0 ? 5500 : 0); // the sending thread ends in between
            }
            ws.queueText("bye");
            ws.close(1000, "");
            Object[] f = WebSocketTest.readFrame(c);
            if (f[0].equals(1)) {
                f = WebSocketTest.readFrame(c);
            }
            assertEquals("a clean close follows", 1000, WebSocketTest.closeCode(f));
        }
    }

    @Test
    public void sa05_sendTimeoutAndAbortEndAStuckSend() throws Exception {
        start(TestServers.builder(), handler().sendTimeout(2500));
        try (RawConnection stuck = open()) {
            Thread sender = blockSender(opened.take());
            sender.join(4000);
            assertFalse("sendTimeout", sender.isAlive());
        }
        server.stop(0);
        opened.clear();
        start(TestServers.builder(), handler());
        try (RawConnection stuck = open()) {
            WebSocket ws = opened.take();
            Thread sender = blockSender(ws);
            long t = System.nanoTime();
            ws.abort();
            assertTrue(System.nanoTime() - t < 500000000L);
            sender.join(2000);
            assertFalse("abort", sender.isAlive());
        }
    }

    /** A send in progress is only stuck if the peer takes nothing; a slow one gets the rest and a close frame. */
    private void slowPeerGetsTheWholeMessage(boolean stopServer) throws Exception {
        start(TestServers.builder(), handler());
        final byte[] message = new byte[4 << 20];
        try (RawConnection c = new RawConnection(server.getPort(), 16 * 1024)) {
            assertEquals(101, handshake(c, ""));
            final WebSocket ws = opened.take();
            Thread sender = new Thread(() -> {
                try {
                    ws.sendBinary(message);
                } catch (IOException e) {
                    events.add("send failed: " + e);
                }
            });
            sender.start();
            Thread.sleep(100);
            Thread closer = new Thread(() -> {
                if (stopServer) {
                    server.stop(20000);
                } else {
                    ws.close(1000, "");
                }
            });
            closer.start();
            java.io.InputStream in = c.input();
            assertEquals(0x82, in.read());
            assertEquals(127, in.read());
            byte[] b = new byte[64 * 1024];
            for (int left = 8 + message.length; left > 0;) {
                int n = in.read(b, 0, Math.min(b.length, left));
                assertTrue("cut off with " + left + " bytes left: " + events, n > 0);
                left -= n;
                Thread.sleep(n * 1000L / (1 << 20)); // about 1 MB/s
            }
            assertEquals(stopServer ? 1001 : 1000, WebSocketTest.closeCode(WebSocketTest.readFrame(c)));
            c.close();
            closer.join(5000);
        }
    }

    @Test
    public void closeLetsASlowPeerFinishTheMessage() throws Exception {
        slowPeerGetsTheWholeMessage(false);
    }

    @Test
    public void stopLetsASlowPeerFinishTheMessage() throws Exception {
        slowPeerGetsTheWholeMessage(true);
    }

    @Test
    public void sa06_nothingIsDeliveredAfterAbort() throws Exception {
        final java.util.concurrent.atomic.AtomicInteger delivered = new java.util.concurrent.atomic.AtomicInteger();
        start(TestServers.builder(), new WebSocketHandler(handshake -> new WebSocketAdapter() {

            @Override
            public void onText(WebSocket ws, String text) {
                delivered.incrementAndGet();
                ws.abort();
            }

            @Override
            public void onClose(WebSocket ws, int code, String reason) {
                events.add("close");
            }
        }));
        try (RawConnection c = open()) {
            java.io.ByteArrayOutputStream all = new java.io.ByteArrayOutputStream();
            for (int i = 0; i < 10; i++) {
                all.write(text("m" + i));
            }
            c.send(all.toByteArray());
            assertNotNull(events.poll(5, TimeUnit.SECONDS));
            assertEquals(1, delivered.get());
        }
    }

    @Test
    public void sa06_messagesAfterCloseAreDroppedAndTheConnectionEnds() throws Exception {
        start(TestServers.builder(), handler());
        try (RawConnection c = open()) {
            WebSocket ws = opened.take();
            c.send(text("before"));
            assertEquals("before", events.poll(3, TimeUnit.SECONDS));
            ws.close(1008, "go away");
            long end = System.currentTimeMillis() + 9000;
            try {
                while (System.currentTimeMillis() < end && events.isEmpty()) {
                    c.send(text("after"));
                    Thread.sleep(100);
                }
            } catch (IOException closed) {
                // expected
            }
            String next = events.poll(1, TimeUnit.SECONDS);
            assertNotNull("still connected", next);
            assertTrue(next, next.startsWith("close "));
        }
    }

    @Test
    public void sa06_silentPeerIsDroppedSoonAfterClose() throws Exception {
        start(TestServers.builder(), handler());
        try (RawConnection c = open()) {
            WebSocket ws = opened.take();
            Thread.sleep(200); // its reader now waits for the ping interval of 30 s
            ws.close(1000, "");
            assertNotNull(events.poll(9, TimeUnit.SECONDS));
        }
    }

    @Test
    public void sa20_oversizedContinuationIsRefusedFromItsLength() throws Exception {
        start(TestServers.builder(), handler().maxMessageBytes(100000));
        try (RawConnection c = open()) {
            c.send(WebSocketTest.frame(1, new byte[60000], true, false));
            byte[] next = WebSocketTest.frame(0, new byte[60000], true, true);
            c.send(java.util.Arrays.copyOf(next, 8)); // header and mask only
            Object[] close = WebSocketTest.readFrame(c);
            assertEquals(8, close[0]);
            assertEquals(1009, WebSocketTest.closeCode(close));
        }
    }

    @Test
    public void sa20_oneAddressCannotTakeEverySlot() throws Exception {
        start(TestServers.builder(), handler());
        RawConnection[] all = new RawConnection[9];
        try {
            for (int i = 0; i < 9; i++) {
                all[i] = new RawConnection(server.getPort());
                assertEquals("connection " + i, i < 8 ? 101 : 503, handshake(all[i], ""));
            }
            all[0].close();
            assertNotNull(events.poll(3, TimeUnit.SECONDS));
            Thread.sleep(200);
            all[0] = open();
        } finally {
            for (RawConnection c : all) {
                if (c != null) {
                    c.close();
                }
            }
        }
    }

    @Test
    public void sa21_insecureOriginIsNotSameOriginOverTls() throws Exception {
        start(TestServers.builder().filter(new ForwardedHeadersFilter("127.0.0.1")), handler());
        String host = "127.0.0.1:" + server.getPort();
        String tls = "X-Forwarded-Proto: https\r\n";
        assertEquals(403, status(tls + "Origin: http://" + host + "\r\n"));
        assertEquals(101, status(tls + "Origin: https://" + host + "\r\n"));
        assertEquals(101, status("Origin: http://" + host + "\r\n"));
    }

    private int status(String headers) throws IOException {
        try (RawConnection c = new RawConnection(server.getPort())) {
            return handshake(c, headers);
        }
    }

    @Test
    public void sa39_closeRefusesUnsendableCodesAndCutsReasonsBetweenCharacters() throws Exception {
        start(TestServers.builder(), handler());
        try (RawConnection c = open()) {
            WebSocket ws = opened.take();
            for (int code : new int[] {0, 999, 1005, 1006, 1015, 5000, 66536}) {
                try {
                    ws.close(code, "");
                    fail("accepted " + code);
                } catch (IllegalArgumentException expected) {
                    assertTrue(ws.isOpen());
                }
            }
            StringBuilder reason = new StringBuilder("x");
            for (int i = 0; i < 50; i++) {
                reason.append('가');
            }
            ws.close(4000, reason.toString());
            byte[] payload = (byte[]) WebSocketTest.readFrame(c)[1];
            assertEquals(reason.substring(0, 41), new String(payload, 2, payload.length - 2, "UTF-8"));
        }
    }
}
