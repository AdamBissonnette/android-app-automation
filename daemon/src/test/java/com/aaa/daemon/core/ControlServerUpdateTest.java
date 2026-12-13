package com.aaa.daemon.core;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

public class ControlServerUpdateTest {
    private static final class Stub implements UpdateApi {
        boolean configured = true, available;
        final List<String> calls = new ArrayList<>();

        @Override public boolean configured() { return configured; }

        @Override public Map<String, Object> status() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("configured", configured);
            m.put("phase", "idle");
            m.put("message", "update available: 2.0 <b>");
            m.put("available", available);
            m.put("remoteVersion", "2.0");
            m.put("lastUpdate", "ok earlier");
            return m;
        }

        @Override public Map<String, Object> check() {
            calls.add("check");
            return status();
        }

        @Override public Map<String, Object> start(boolean force) {
            calls.add(force ? "start-force" : "start");
            Map<String, Object> m = status();
            m.put("started", true);
            return m;
        }
    }

    private Control control;
    private ControlServer server;
    private final Stub stub = new Stub();

    @Before public void up() throws Exception {
        control = new Control("f", null, () -> 0.06);
        server = new ControlServer(control, 0);
    }

    @After public void down() { server.close(); }

    private int code;
    private String location;

    private String call(String method, String path, String accept) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL("http://127.0.0.1:" + server.port() + path).openConnection();
        c.setInstanceFollowRedirects(false);
        c.setRequestMethod(method);
        c.setRequestProperty("Accept", accept);
        if (method.equals("POST")) {
            c.setDoOutput(true);
            c.getOutputStream().write(new byte[0]);
        }
        code = c.getResponseCode();
        location = c.getHeaderField("Location");
        InputStream in = code >= 400 ? c.getErrorStream() : c.getInputStream();
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        byte[] buf = new byte[4096];
        int n;
        while (in != null && (n = in.read(buf)) > 0) b.write(buf, 0, n);
        return new String(b.toByteArray(), StandardCharsets.UTF_8);
    }

    @Test public void statusAlwaysHasTheVersion() throws Exception {
        String body = call("GET", "/status", "*/*");
        assertTrue(body, body.contains("\"version\":\"" + BuildInfo.VERSION + "\""));
        assertFalse(body.contains("\"update\""));
    }

    @Test public void statusIncludesTheUpdaterWhenSet() throws Exception {
        server.setUpdater(stub);
        String body = call("GET", "/status", "*/*");
        assertTrue(body, body.contains("\"update\"") && body.contains("update available"));
    }

    @Test public void updateEndpointsAreConflictWhenOff() throws Exception {
        assertEquals(409, codeOf("POST", "/update"));
        assertEquals(409, codeOf("POST", "/update/check"));
        stub.configured = false;
        server.setUpdater(stub);
        assertEquals(409, codeOf("POST", "/update"));
        assertTrue(stub.calls.isEmpty());
    }

    private int codeOf(String m, String p) throws Exception {
        call(m, p, "*/*");
        return code;
    }

    @Test public void updateIsPostOnly() throws Exception {
        server.setUpdater(stub);
        assertEquals(405, codeOf("GET", "/update"));
        assertTrue(stub.calls.isEmpty());
        String body = call("POST", "/update", "*/*");
        assertEquals(200, code);
        assertTrue(body.contains("\"started\":true"));
        call("POST", "/update?force=1", "*/*");
        assertEquals("[start, start-force]", stub.calls.toString());
    }

    @Test public void checkWorksWithGetOrPost() throws Exception {
        server.setUpdater(stub);
        assertEquals(200, codeOf("GET", "/update/check"));
        assertEquals(200, codeOf("POST", "/update/check"));
        assertEquals("[check, check]", stub.calls.toString());
    }

    @Test public void aBrowserIsSentBackToThePage() throws Exception {
        server.setUpdater(stub);
        call("POST", "/update", "text/html");
        assertEquals(303, code);
        assertEquals("/", location);
    }

    @Test public void theUpdateEndpointsKeepTheLoopbackOnlyRule() throws Exception {
        server.setUpdater(stub);
        try (java.net.Socket s = new java.net.Socket("127.0.0.1", server.port())) {
            s.getOutputStream().write(("POST /update HTTP/1.1\r\nHost: 127.0.0.1:" + server.port() + "\r\nOrigin: http://evil.example\r\nContent-Length: 0\r\n\r\n")
                .getBytes(StandardCharsets.ISO_8859_1));
            s.getOutputStream().flush();
            byte[] buf = new byte[64];
            int n = s.getInputStream().read(buf);
            assertTrue(new String(buf, 0, n, StandardCharsets.ISO_8859_1).startsWith("HTTP/1.1 403"));
        }
        assertTrue(stub.calls.isEmpty());
    }

    @Test public void thePageShowsVersionAndTheButtons() throws Exception {
        String off = call("GET", "/", "text/html");
        assertTrue(off.contains("<dt>Version</dt><dd>" + BuildInfo.VERSION + "</dd>"));
        assertTrue(off, off.contains("off (no updateUrl in config.json)"));
        assertFalse(off.contains("/update/check"));
        server.setUpdater(stub);
        String on = call("GET", "/", "text/html");
        assertTrue(on.contains("action=/update/check"));
        assertTrue(on.contains("update available: 2.0 &lt;b&gt;"));
        assertTrue(on.contains("ok earlier"));
        assertFalse("no Update button when nothing is new", on.contains("action=/update>"));
        stub.available = true;
        assertTrue(call("GET", "/", "text/html").contains("action=/update><button class=go>Update to 2.0</button>"));
    }
}
