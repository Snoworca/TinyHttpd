package com.snoworca.tinyhttpd.webserver;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.file.Files;

import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.rules.Timeout;

import com.snoworca.tinyhttpd.TinyHttpd;
import com.snoworca.tinyhttpd.http.Handler;
import com.snoworca.tinyhttpd.http.MimeTypes;
import com.snoworca.tinyhttpd.testing.RawConnection;
import com.snoworca.tinyhttpd.testing.RawConnection.RawResponse;
import com.snoworca.tinyhttpd.testing.TestServers;

/** Regressions for the 2026-12-30 audit (SA-nn). */
public class StaticFileSecurityTest {

    @Rule
    public Timeout timeout = Timeout.seconds(60);

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    private File root;

    private TinyHttpd server;

    @Before
    public void files() throws IOException {
        root = tmp.newFolder("www");
        write("hello.txt", "hello");
    }

    @After
    public void stop() {
        if (server != null) {
            server.stop(200);
        }
    }

    private File write(String path, String content) throws IOException {
        File f = new File(root, path);
        f.getParentFile().mkdirs();
        try (FileOutputStream out = new FileOutputStream(f)) {
            out.write(content.getBytes("UTF-8"));
        }
        return f;
    }

    private void start(Handler h) throws IOException {
        server = TestServers.builder().port(0).hostCheck(false).handler(h).build();
        server.start();
    }

    private RawResponse get(String path) throws IOException {
        try (RawConnection c = new RawConnection(server.getPort())) {
            c.send("GET " + path + " HTTP/1.1\r\nHost: x\r\nConnection: close\r\n\r\n");
            return c.read();
        }
    }

    /** The check cannot be made atomic with API 21; this is the state an attacker's swap leaves behind. */
    @Test
    public void sa19_fileReplacedByALinkIsNotOpened() throws Exception {
        File file = new File(root, "hello.txt").getCanonicalFile();
        StaticFileHandler.CheckedFile checked = new StaticFileHandler.CheckedFile(file, "hello.txt");
        checked.openChannel().close();
        File outside = tmp.newFile("outside.txt");
        assertTrue(file.delete());
        Files.createSymbolicLink(file.toPath(), outside.toPath());
        try {
            checked.openChannel().close();
            fail("opened a file outside the root");
        } catch (IOException expected) {
            assertTrue(expected.getMessage(), expected.getMessage().contains("replaced"));
        }
    }

    @Test
    public void sa22_largeListingIsComplete() throws Exception {
        for (int i = 0; i < 1500; i++) {
            write("many/a-rather-long-file-name-" + i + ".txt", "");
        }
        start(new StaticFileHandler(root).directoryListing(true));
        RawResponse r = get("/many/");
        assertEquals("chunked", r.header("transfer-encoding")); // streamed, not collected in memory
        assertTrue(r.body.endsWith("</ul></body></html>"));
        assertEquals(1500, r.body.split("<li><a href=\"a-rather").length - 1);
    }

    @Test
    public void sa23_hiddenFilesAreNotServed() throws Exception {
        write(".env", "x");
        write(".git/config", "x");
        write("a/.b/c.txt", "x");
        write(".well-known/security.txt", "contact");
        start(new StaticFileHandler(root));
        for (String p : new String[] {"/.env", "/%2eenv", "/.git/config", "/.git", "/.git/", "/a/.b/c.txt"}) {
            assertEquals(p, 404, get(p).status());
        }
        assertEquals("contact", get("/.well-known/security.txt").body);
        write(".well-known/.key", "x");
        assertEquals(404, get("/.well-known/.key").status());
        server.stop(0);
        start(new StaticFileHandler(root).serveHidden(true));
        assertEquals("x", get("/.git/config").body);
    }

    @Test
    public void sa35_riskyTypeWithParametersIsStillAnAttachment() throws Exception {
        write("x.sa35", "<script>");
        MimeTypes.register("sa35", "Text/HTML; charset=UTF-8");
        start(new StaticFileHandler(root).untrustedContent(true));
        assertTrue(String.valueOf(get("/x.sa35").header("content-disposition")).startsWith("attachment"));
    }

    @Test
    public void sa37_trailingSlashIsNotAFile() throws Exception {
        start(new StaticFileHandler(root));
        assertEquals(404, get("/hello.txt/").status());
        assertEquals("hello", get("/hello.txt").body);
    }

    @Test
    public void sa38_listingsAndPluginsAreNosniff() throws Exception {
        write("a.up", "x");
        start(new StaticFileHandler(root).directoryListing(true).plugin(new UpperCasePlugin()));
        assertEquals("nosniff", get("/").header("x-content-type-options"));
        assertEquals("nosniff", get("/a.up").header("x-content-type-options"));
    }
}
