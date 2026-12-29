package com.snoworca.tinyhttpd.session;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertTrue;

import java.io.IOException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import org.junit.After;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.Timeout;

import com.snoworca.tinyhttpd.TinyHttpd;
import com.snoworca.tinyhttpd.testing.RawConnection;
import com.snoworca.tinyhttpd.testing.RawConnection.RawResponse;
import com.snoworca.tinyhttpd.testing.TestServers;

/** Regressions for the 2026-12-30 audit (SA-nn). */
public class SessionSecurityTest {

    @Rule
    public Timeout timeout = Timeout.seconds(30);

    private TinyHttpd server;

    private final SessionStore store = SessionStore.memory();

    private final CountDownLatch rotating = new CountDownLatch(1);

    private final CountDownLatch loggedOut = new CountDownLatch(1);

    @After
    public void stop() {
        if (server != null) {
            server.stop(200);
        }
    }

    private void start(SessionFilter f) throws IOException {
        server = TestServers.builder().port(0).hostCheck(false).filter(f).filter(new CsrfFilter()).handler((req, res) -> {
            String p = req.getPath();
            Session s = null;
            if (p.equals("/create")) {
                s = Session.create(req, res);
            } else if (p.equals("/login")) {
                s = Session.create(req, res);
                s.markAuthenticated();
            } else if (p.equals("/rotate")) {
                s = Session.rotate(req, res);
            } else if (p.startsWith("/slow-")) {
                rotating.countDown();
                try {
                    loggedOut.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    throw new IOException(e);
                }
                if (p.equals("/slow-rotate")) {
                    s = Session.rotate(req, res);
                } else {
                    s = Session.get(req);
                    s.markAuthenticated();
                }
            } else if (p.equals("/logout")) {
                Session.invalidate(req, res);
            } else {
                s = Session.get(req);
            }
            res.getWriter().write(s == null ? "none" : s.getId() + "|" + s.getCsrfToken());
        }).build();
        server.start();
    }

    private RawResponse send(String method, String path, String id) throws IOException {
        try (RawConnection c = new RawConnection(server.getPort())) {
            c.send(method + " " + path + " HTTP/1.1\r\nHost: x\r\n" + (id == null ? "" : "Cookie: TSESSIONID=" + id + "\r\n")
                    + "Content-Length: 0\r\n\r\n");
            return c.read();
        }
    }

    private static String id(RawResponse r) {
        return r.body.split("\\|")[0];
    }

    @Test
    public void sa14_addressLimitEvictsItsOldestAnonymousSession() throws Exception {
        start(new SessionFilter(store).maxSessionsPerAddress(3));
        String user = id(send("GET", "/login", null));
        String oldest = id(send("GET", "/create", null));
        Thread.sleep(20);
        String newer = id(send("GET", "/create", null));
        assertEquals(200, send("GET", "/login", null).status());
        assertEquals("none", send("GET", "/show", oldest).body);
        assertEquals(newer, id(send("GET", "/show", newer)));
        assertEquals(user, id(send("GET", "/show", user)));
        assertEquals(200, send("GET", "/login", null).status()); // replaces the last anonymous one
        assertEquals(503, send("GET", "/create", null).status());
        assertEquals(3, store.all().size());
    }

    private RawResponse slowRequestWhileAddressCreatesSessions(final String path) throws Exception {
        start(new SessionFilter(store).maxSessionsPerAddress(3));
        final String id = id(send("GET", "/create", null));
        final RawResponse[] late = new RawResponse[1];
        Thread t = new Thread(() -> {
            try {
                late[0] = send("GET", path, id);
            } catch (IOException e) {
                throw new IllegalStateException(e);
            }
        });
        t.start();
        assertTrue(rotating.await(5, TimeUnit.SECONDS));
        for (int i = 0; i < 5; i++) {
            Thread.sleep(5);
            send("GET", "/create", null);
        }
        loggedOut.countDown();
        t.join();
        assertEquals(200, late[0].status());
        return late[0];
    }

    @Test
    public void sa14_evictionDoesNotBreakALoginInProgress() throws Exception {
        String fresh = id(slowRequestWhileAddressCreatesSessions("/slow-rotate"));
        assertEquals(fresh, id(send("GET", "/show", fresh)));
    }

    @Test
    public void sa14_evictionDoesNotLoseASessionAuthenticatedMeanwhile() throws Exception {
        String same = id(slowRequestWhileAddressCreatesSessions("/slow-login"));
        assertEquals(same, id(send("GET", "/show", same)));
    }

    @Test
    public void sa15_rotationDoesNotReviveALoggedOutSession() throws Exception {
        start(new SessionFilter(store));
        final String id = id(send("GET", "/login", null));
        final RawResponse[] late = new RawResponse[1];
        Thread t = new Thread(() -> {
            try {
                late[0] = send("GET", "/slow-rotate", id);
            } catch (IOException e) {
                throw new IllegalStateException(e);
            }
        });
        t.start();
        assertTrue(rotating.await(5, TimeUnit.SECONDS));
        send("GET", "/logout", id);
        loggedOut.countDown();
        t.join();
        assertEquals(500, late[0].status());
        assertEquals(0, store.all().size());
    }

    @Test
    public void sa28_everyUnsafeMethodIsChecked() throws Exception {
        start(new SessionFilter(store));
        for (String m : new String[] {"POST", "PUT", "PATCH", "DELETE", "MOVE", "COPY", "MKCOL", "PROPPATCH", "LOCK", "X"}) {
            assertEquals(m, 403, send(m, "/show", null).status());
        }
        for (String m : new String[] {"GET", "OPTIONS", "PROPFIND", "REPORT", "SEARCH"}) {
            assertEquals(m, 200, send(m, "/show", null).status());
        }
    }

    @Test
    public void sa31_rotationRenewsTheCsrfToken() throws Exception {
        start(new SessionFilter(store));
        RawResponse before = send("GET", "/create", null);
        RawResponse after = send("GET", "/rotate", id(before));
        assertNotEquals(before.body.split("\\|")[1], after.body.split("\\|")[1]);
    }

    @Test
    public void sa33_lifetimeEndsActiveSessions() throws Exception {
        start(new SessionFilter(store).maxLifetime(600));
        String id = id(send("GET", "/create", null));
        assertEquals(id, id(send("GET", "/show", id)));
        for (int i = 0; i < 5; i++) {
            Thread.sleep(200);
            send("GET", "/show", id);
        }
        assertEquals("none", send("GET", "/show", id).body);
    }

    @Test
    public void sa33_idleTimeSurvivesAClockSetBack() throws Exception {
        start(new SessionFilter(store).maxInactive(300));
        String id = id(send("GET", "/create", null));
        store.find(id).lastAccess = System.currentTimeMillis() + 3600000; // as if the clock was then set back
        Thread.sleep(500);
        assertEquals("none", send("GET", "/show", id).body);
        assertFalse(store.all().iterator().hasNext());
    }
}
