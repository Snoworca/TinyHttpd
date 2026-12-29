package com.snoworca.tinyhttpd.junit.engine;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.IOException;
import java.io.InputStream;
import java.net.Socket;

import javax.net.ssl.SSLSocket;

import org.junit.Test;

import com.snoworca.tinyhttpd.TinyHttpd;
import com.snoworca.tinyhttpd.http.EventBroadcaster;
import com.snoworca.tinyhttpd.http.EventStream;
import com.snoworca.tinyhttpd.http.MultipartLimits;
import com.snoworca.tinyhttpd.http.MultipartReader;
import com.snoworca.tinyhttpd.http.Part;
import com.snoworca.tinyhttpd.http.filter.ForwardedHeadersFilter;
import com.snoworca.tinyhttpd.http.filter.GzipFilter;
import com.snoworca.tinyhttpd.testing.RawConnection;
import com.snoworca.tinyhttpd.testing.RawConnection.RawResponse;
import com.snoworca.tinyhttpd.testing.TestServers;
import com.snoworca.tinyhttpd.testing.TestTls;

/** Regressions for the 2026-12-30 audit (SA-nn). */
public class SecurityAuditTest extends EngineTestBase {

    private RawResponse exchange(String raw) throws IOException {
        try (RawConnection c = connect()) {
            c.send(raw);
            return c.read();
        }
    }

    private static String post(String headers, String body) {
        return "POST /echo HTTP/1.1\r\nHost: x\r\nConnection: close\r\n" + headers + "\r\n" + body;
    }

    private void echo() {
        routes.put("/echo", (req, res) -> {
            StringBuilder sb = new StringBuilder();
            InputStream in = req.getInputStream();
            for (int b; (b = in.read()) >= 0;) {
                sb.append((char) b);
            }
            res.getWriter().write(sb.toString());
        });
    }

    // ------------------------------------------------------------------ SA-02

    /** Sends the start of a TLS record, then one byte at a time, so the server's read never returns. */
    private String trickleRecord(Socket raw, long maxMillis) throws Exception {
        long end = System.currentTimeMillis() + maxMillis;
        try {
            raw.getOutputStream().write(new byte[] {23, 3, 3, 64, 0});
            while (System.currentTimeMillis() < end) {
                Thread.sleep(100);
                raw.getOutputStream().write(1);
            }
            return "open";
        } catch (IOException closed) {
            return "closed";
        }
    }

    private void partialRecordIsCut(String request, boolean readResponse) throws Exception {
        tls = true;
        echo();
        routes.put("/skip", (req, res) -> res.getWriter().write("ok"));
        start(TestServers.builder().lingerTimeout(300).bodyReadTimeout(500));
        try (Socket raw = new Socket("127.0.0.1", port)) {
            SSLSocket s = (SSLSocket) TestTls.socketFactory().createSocket(raw, "localhost", port, false);
            s.startHandshake();
            s.getOutputStream().write(request.getBytes("US-ASCII"));
            if (readResponse) {
                assertTrue(s.getInputStream().read() >= 0);
            }
            assertEquals("closed", trickleRecord(raw, 25000));
        }
    }

    @Test
    public void sa02_partialTlsRecordDoesNotHoldLinger() throws Exception {
        partialRecordIsCut("GET /skip HTTP/1.1\r\nHost: x\r\nConnection: close\r\n\r\n", true);
    }

    @Test
    public void sa02_partialTlsRecordDoesNotHoldDrain() throws Exception {
        partialRecordIsCut("POST /skip HTTP/1.1\r\nHost: x\r\nContent-Length: 1000\r\n\r\n", true);
    }

    @Test
    public void sa02_partialTlsRecordDoesNotHoldBodyRead() throws Exception {
        partialRecordIsCut("POST /echo HTTP/1.1\r\nHost: x\r\nContent-Length: 1000\r\n\r\n", false);
    }

    // ------------------------------------------------------------------ multipart, SA-04 and SA-12

    private static String multipart(String boundary, String partHeader, String content) {
        String body = "--" + boundary + "\r\n" + partHeader + "\r\n\r\n" + content + "\r\n--" + boundary + "--\r\n";
        return post("Content-Type: multipart/form-data; boundary=" + boundary + "\r\nContent-Length: " + body.length()
                + "\r\n", body);
    }

    private void multipartRoute(MultipartLimits limits) {
        routes.put("/echo", (req, res) -> {
            MultipartReader r = req.readMultipart(limits);
            Part p = r.next();
            long n = 0;
            InputStream in = p.getInputStream();
            while (in.read() >= 0) {
                n++;
            }
            res.getWriter().write(p.getName() + " " + p.getHeader("X-Long").length() + " " + n + " " + r.next());
        });
    }

    @Test
    public void sa04_unlimitedPartHeaderIsReadNotSpunOn() throws Exception {
        multipartRoute(MultipartLimits.of(1 << 20, 10).withMaxPartHeaderBytes(TinyHttpd.UNLIMITED));
        start();
        RawResponse r = exchange(multipart("b", "Content-Disposition: form-data; name=\"f\"\r\nX-Long: "
                + repeat('h', 40000), "data"));
        assertEquals("f 40000 4 null", r.body);
    }

    @Test
    public void sa04_partHeaderLimitStillApplies() throws Exception {
        multipartRoute(MultipartLimits.of(1 << 20, 10).withMaxPartHeaderBytes(20000));
        start();
        assertEquals("f 19000 1 null", exchange(multipart("b",
                "Content-Disposition: form-data; name=\"f\"\r\nX-Long: " + repeat('h', 19000), "d")).body);
        assertEquals(413, exchange(multipart("b", "X-Long: " + repeat('h', 21000), "d")).status());
    }

    @Test
    public void sa12_singleByteReadsDoNotRescanTheBuffer() throws Exception {
        multipartRoute(MultipartLimits.of(1 << 20, 10));
        start();
        String request = multipart(repeat('a', 70), "Content-Disposition: form-data; name=\"f\"\r\nX-Long: h",
                repeat('a', 128 * 1024));
        long t = System.nanoTime();
        assertEquals("f 1 131072 null", exchange(request).body);
        long ms = (System.nanoTime() - t) / 1000000;
        assertTrue("took " + ms + " ms", ms < 2500); // rescanning needed over 20 s
    }

    @Test
    public void sa12_delimiterLookalikesAreContent() throws Exception {
        multipartRoute(MultipartLimits.of(1 << 20, 10).withBufferBytes(1024));
        start();
        StringBuilder content = new StringBuilder();
        for (int i = 0; i < 2000; i++) {
            content.append("\r\n--bounda").append("\r\r\n-");
        }
        assertEquals("f 1 " + content.length() + " null", exchange(multipart("boundary",
                "Content-Disposition: form-data; name=\"f\"\r\nX-Long: h", content.toString())).body);
    }

    // ------------------------------------------------------------------ header parsing, SA-07, SA-08, SA-10, SA-11

    @Test
    public void sa07_emptyTransferCodingIs400() throws Exception {
        echo();
        start();
        for (String te : new String[] {",", ",,", " , ", "chunked,", ",chunked", ""}) {
            assertEquals("[" + te + "]", 400, exchange(post("Transfer-Encoding: " + te + "\r\n", "0\r\n\r\n")).status());
        }
    }

    @Test
    public void sa08_degenerateListHeadersAreIgnored() throws Exception {
        routes.put("/echo", (req, res) -> res.getWriter().write(req.getServerName() + " " + req.getServerPort()));
        start(TestServers.builder().filter(new GzipFilter()).filter(new ForwardedHeadersFilter("127.0.0.1")));
        for (String h : new String[] {"Accept-Encoding: ;", "Accept-Encoding: ,;", "X-Forwarded-Host: ,",
                "X-Forwarded-Host:", "X-Forwarded-Port: ,"}) {
            RawResponse r = exchange(post(h + "\r\n", ""));
            assertEquals(h, 200, r.status());
            assertEquals(h, "x 80", r.body);
        }
    }

    @Test
    public void sa10_controlCharactersInHeaderValuesAre400() throws Exception {
        echo();
        start();
        for (char c : new char[] {1, 0x0b, 0x0c, 0x1f, 0x7f}) {
            assertEquals(400, exchange(post("Transfer-Encoding: " + c + "chunked\r\n", "0\r\n\r\n")).status());
            assertEquals(400, exchange(post("Content-Length: " + c + "5\r\n", "hello")).status());
            assertEquals(400, exchange(post("X-Any: a" + c + "b\r\n", "")).status());
        }
        assertEquals(200, exchange(post("X-Any: a\tb \t\r\n", "")).status());
    }

    @Test
    public void sa11_absoluteFormAuthorityIsValidated() throws Exception {
        routes.put("/", (req, res) -> res.getWriter().write(req.getServerName() + " " + req.getServerPort()));
        start();
        for (String a : new String[] {"[::1]evil.example", "127.0.0.1:-5", "127.0.0.1:80:90", "127.0.0.1:x", "a\"b"}) {
            assertEquals(a, 400, exchange("GET http://" + a + "/ HTTP/1.1\r\nHost: x\r\nConnection: close\r\n\r\n")
                    .status());
        }
        assertEquals("[::1] 81", exchange("GET http://[::1]:81/ HTTP/1.1\r\nHost: x\r\nConnection: close\r\n\r\n").body);
    }

    @Test
    public void absoluteFormHostReplacesTheHostHeader() throws Exception {
        routes.put("/", (req, res) -> res.getWriter().write(req.getHeader("Host") + " " + req.getServerName()));
        start();
        assertEquals("a.example:81 a.example",
                exchange("GET http://a.example:81/ HTTP/1.1\r\nhost: b.example\r\nConnection: close\r\n\r\n").body);
    }

    // ------------------------------------------------------------------ SA-09

    @Test
    public void sa09_bodyRateAppliesToLargeReads() throws Exception {
        routes.put("/echo", (req, res) -> {
            byte[] big = new byte[64 * 1024];
            while (req.getInputStream().read(big) >= 0) {
                // discard
            }
        });
        start(TestServers.builder().minRequestBodyRate(1000));
        try (RawConnection c = connect()) {
            c.send(post("Content-Length: 100000\r\n", ""));
            long end = System.currentTimeMillis() + 9000;
            int available = 0;
            while (System.currentTimeMillis() < end && (available = c.input().available()) == 0) {
                try {
                    c.send("x");
                } catch (IOException closed) {
                    return;
                }
                Thread.sleep(200);
            }
            assertTrue("a trickled body was never cut", available > 0);
            assertEquals(408, c.read().status());
        }
    }

    // ------------------------------------------------------------------ SA-13

    @Test
    public void sa13_formFieldCountIsBounded() throws Exception {
        routes.put("/echo", (req, res) -> res.getWriter().write("" + req.readForm(1 << 20).size()));
        start();
        String type = "Content-Type: application/x-www-form-urlencoded\r\nContent-Length: ";
        StringBuilder ok = new StringBuilder("k=v");
        for (int i = 1; i < 10000; i++) {
            ok.append('&').append(i);
        }
        assertEquals("10000", exchange(post(type + ok.length() + "\r\n", ok.toString())).body);
        String over = ok + "&one=more";
        assertEquals(413, exchange(post(type + over.length() + "\r\n", over)).status());
    }

    @Test
    public void sa13_declaredFormLengthReservesNoMemory() throws Exception {
        routes.put("/echo", (req, res) -> req.readForm(TinyHttpd.UNLIMITED));
        start();
        try (RawConnection c = connect()) {
            c.send(post("Content-Type: application/x-www-form-urlencoded\r\nContent-Length: 2147483000\r\n", "a=b"));
            c.shutdownOutput();
            assertEquals("truncated body, not OutOfMemoryError", 400, c.read().status());
        }
    }

    // ------------------------------------------------------------------ SA-17, SA-18, SA-25

    @Test
    public void sa17_onlyIpAddressesAreTakenFromForwardedFor() throws Exception {
        routes.put("/echo", (req, res) -> res.getWriter().write(req.getRemoteAddr()));
        start(TestServers.builder().filter(new ForwardedHeadersFilter("127.0.0.1")));
        assertEquals("127.0.0.1", exchange(post("X-Forwarded-For: 1.2.3.4 \"GET /\"\r\n", "")).body);
        assertEquals("127.0.0.1", exchange(post("X-Forwarded-For: 9.9.9.9, unknown\r\n", "")).body);
        assertEquals("1.2.3.4", exchange(post("X-Forwarded-For: 6.6.6.6, 1.2.3.4\r\n", "")).body);
        assertEquals("2001:db8::1", exchange(post("X-Forwarded-For: 2001:db8::1\r\n", "")).body);
    }

    @Test
    public void sa18_subscribingDropsClosedStreams() throws Exception {
        EventBroadcaster b = new EventBroadcaster();
        routes.put("/echo", (req, res) -> {
            EventStream s = res.startEventStream();
            b.subscribe(s);
            s.close();
        });
        start();
        for (int i = 0; i < 5; i++) {
            exchange(post("", ""));
        }
        assertTrue("size " + b.size(), b.size() <= 1);
    }

    @Test
    public void sa25_outputBufferHasALowerBound() {
        try {
            TestServers.builder().handler(router).outputBufferBytes(17).build();
            fail("accepted");
        } catch (IllegalArgumentException e) {
            assertTrue(e.getMessage(), e.getMessage().contains("outputBufferBytes"));
        }
        assertFalse(TestServers.builder().handler(router).outputBufferBytes(256).build().isAlive());
    }
}
