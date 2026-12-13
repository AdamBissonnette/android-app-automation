package com.aaa.daemon.core;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.Socket;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

public class ControlServerTest {
    private Control control;
    private ControlServer server;
    private final CountDownLatch stopped = new CountDownLatch(1);

    @Before public void up() throws Exception {
        control = new Control("f", "com.example.game", () -> 0.06);
        control.onStop(stopped::countDown);
        control.observe("com.example.game", true);
        server = new ControlServer(control, 0);
    }

    @After public void down() {
        server.close();
    }

    private String base() { return "http://127.0.0.1:" + server.port(); }

    private static final class Reply {
        int code;
        String body, location, type;
    }

    private Reply call(String method, String path, String accept, String contentType) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(base() + path).openConnection();
        c.setInstanceFollowRedirects(false);
        c.setRequestMethod(method);
        c.setRequestProperty("Accept", accept != null ? accept : "*/*"); // HttpURLConnection would otherwise claim to be a browser
        if (contentType != null) {
            c.setRequestProperty("Content-Type", contentType);
            c.setDoOutput(true);
            c.getOutputStream().write(new byte[0]);
        }
        Reply r = new Reply();
        r.code = c.getResponseCode();
        r.location = c.getHeaderField("Location");
        r.type = c.getContentType();
        InputStream in = r.code >= 400 ? c.getErrorStream() : c.getInputStream();
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        if (in != null) {
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) > 0) b.write(buf, 0, n);
        }
        r.body = new String(b.toByteArray(), StandardCharsets.UTF_8);
        return r;
    }

    private static String raw(int port, String request) throws Exception {
        try (Socket s = new Socket("127.0.0.1", port)) {
            s.setSoTimeout(3000);
            s.getOutputStream().write(request.getBytes(StandardCharsets.ISO_8859_1));
            s.getOutputStream().flush();
            ByteArrayOutputStream b = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = s.getInputStream().read(buf)) > 0) b.write(buf, 0, n);
            return new String(b.toByteArray(), StandardCharsets.ISO_8859_1);
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> obj(String body) { return (Map<String, Object>) Json.parse(body); }

    @Test public void listensOnLoopbackOnly() throws Exception {
        assertTrue(server.url().startsWith("http://127.0.0.1:"));
        java.lang.reflect.Field f = ControlServer.class.getDeclaredField("server");
        f.setAccessible(true);
        assertTrue(((java.net.ServerSocket) f.get(server)).getInetAddress().isLoopbackAddress());
    }

    @Test public void statusJson() throws Exception {
        Reply r = call("GET", "/status", null, null);
        assertEquals(200, r.code);
        assertTrue(r.type.startsWith("application/json"));
        Map<String, Object> s = obj(r.body);
        assertEquals("RUNNING", s.get("state"));
        assertEquals("f", s.get("mode"));
        assertEquals("com.example.game", s.get("app"));
        assertEquals(0.06, (Double) s.get("timing"), 1e-9);
    }

    @Test public void pageHasStateAndButtons() throws Exception {
        Reply r = call("GET", "/", "text/html", null);
        assertEquals(200, r.code);
        assertTrue(r.type.startsWith("text/html"));
        assertTrue(r.body.contains("RUNNING"));
        assertTrue(r.body.contains("com.example.game"));
        assertTrue(r.body.contains("action=/pause"));
        assertTrue(r.body.contains(">Pause<"));
        assertTrue(r.body.contains("action=/stop"));
        assertTrue(r.body.contains("viewport"));
        call("POST", "/pause", null, null);
        r = call("GET", "/", "text/html", null);
        assertTrue(r.body.contains("PAUSED"));
        assertTrue(r.body.contains("action=/resume"));
        assertTrue(r.body.contains(">Resume<"));
    }

    @Test public void pauseResumeToggleOverHttp() throws Exception {
        assertEquals("PAUSED", obj(call("POST", "/pause", "*/*", null).body).get("state"));
        assertTrue(control.manualPaused());
        assertEquals("RUNNING", obj(call("GET", "/resume", null, null).body).get("state"));
        assertEquals("PAUSED", obj(call("POST", "/toggle", null, null).body).get("state"));
        assertEquals("RUNNING", obj(call("GET", "/toggle", null, null).body).get("state"));
    }

    @Test public void browserActionsRedirectHome() throws Exception {
        Reply r = call("POST", "/pause", "text/html,application/xhtml+xml", "application/x-www-form-urlencoded");
        assertEquals(303, r.code);
        assertEquals("/", r.location);
        assertEquals(Control.State.PAUSED, control.state());
        r = call("GET", "/resume", "text/html", null); // a bookmark
        assertEquals(303, r.code);
        assertEquals(Control.State.RUNNING, control.state());
        r = call("GET", "/pause?json=1", "text/html", null);
        assertEquals(200, r.code);
    }

    @Test public void waitingForAppShowsOnThePage() throws Exception {
        control.observe("com.android.launcher3", true);
        assertEquals("WAITING_FOR_APP", obj(call("GET", "/status", null, null).body).get("state"));
        assertTrue(call("GET", "/", null, null).body.contains("Waiting for com.example.game"));
        call("POST", "/pause", null, null);
        assertEquals("PAUSED", obj(call("GET", "/status", null, null).body).get("state"));
    }

    @Test public void stopStopsOnce() throws Exception {
        assertEquals("STOPPING", obj(call("POST", "/stop", null, null).body).get("state"));
        assertTrue(stopped.await(2, TimeUnit.SECONDS));
        assertEquals("STOPPING", obj(call("GET", "/status", null, null).body).get("state"));
    }

    @Test public void unknownPathAndMethod() throws Exception {
        assertEquals(404, call("GET", "/nope", null, null).code);
        assertTrue(raw(server.port(), "DELETE /pause HTTP/1.1\r\nHost: 127.0.0.1\r\n\r\n").startsWith("HTTP/1.1 405"));
        assertFalse(control.manualPaused());
    }

    @Test public void foreignHostOrOriginRefused() throws Exception {
        String p = "POST /pause HTTP/1.1\r\n";
        assertTrue(raw(server.port(), p + "Host: evil.example\r\n\r\n").startsWith("HTTP/1.1 403"));
        assertTrue(raw(server.port(), p + "Host: 127.0.0.1:" + server.port() + "\r\nOrigin: https://evil.example\r\n\r\n").startsWith("HTTP/1.1 403"));
        assertTrue(raw(server.port(), p + "Host: 127.0.0.1\r\nOrigin: null\r\n\r\n").startsWith("HTTP/1.1 403"));
        assertFalse(control.manualPaused());
        assertTrue(raw(server.port(), p + "Host: localhost:" + server.port() + "\r\nOrigin: http://127.0.0.1:" + server.port() + "\r\n\r\n").startsWith("HTTP/1.1 200"));
        assertTrue(control.manualPaused());
    }

    @Test public void silentClientDoesNotBlockOthers() throws Exception {
        try (Socket idle = new Socket("127.0.0.1", server.port())) {
            assertEquals(200, call("GET", "/status", null, null).code);
        }
    }
}
