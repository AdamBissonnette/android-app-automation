package com.aaa.daemon.core;

import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * A tiny HTTP server on 127.0.0.1 only: a page with Pause/Resume and Stop, and /status, /pause, /resume,
 * /toggle, /stop. Browsers get a redirect back to the page after an action, everything else gets JSON.
 */
public final class ControlServer implements Closeable {
    private final Control control;
    private final ServerSocket server;
    private final ExecutorService pool;
    private final Thread acceptor;

    /** Binds 127.0.0.1:port (0 picks a free port) and starts serving. */
    public ControlServer(Control control, int port) throws IOException {
        this.control = control;
        server = new ServerSocket(port, 16, InetAddress.getByName("127.0.0.1"));
        pool = Executors.newCachedThreadPool(r -> {
            Thread t = new Thread(r, "aaa-control");
            t.setDaemon(true);
            return t;
        });
        acceptor = new Thread(this::acceptLoop, "aaa-control-accept");
        acceptor.setDaemon(true);
        acceptor.start();
    }

    public int port() { return server.getLocalPort(); }

    public String url() { return "http://127.0.0.1:" + port() + "/"; }

    @Override public void close() {
        try {
            server.close();
        } catch (IOException ignored) {
            // closing
        }
        pool.shutdownNow();
    }

    private void acceptLoop() {
        while (!server.isClosed()) {
            try {
                final Socket s = server.accept();
                pool.execute(() -> handle(s));
            } catch (IOException e) {
                return;
            } catch (RuntimeException e) {
                return;
            }
        }
    }

    private void handle(Socket s) {
        try (Socket sock = s) {
            sock.setSoTimeout(3000);
            InputStream in = sock.getInputStream();
            String requestLine = line(in);
            if (requestLine == null || requestLine.isEmpty()) return;
            Map<String, String> headers = new HashMap<>();
            int total = 0;
            String h;
            while ((h = line(in)) != null && !h.isEmpty()) {
                if ((total += h.length()) > 16384) {
                    send(sock.getOutputStream(), 431, "text/plain", "headers too large", null);
                    return;
                }
                int c = h.indexOf(':');
                if (c > 0) headers.put(h.substring(0, c).trim().toLowerCase(Locale.US), h.substring(c + 1).trim());
            }
            int len = 0;
            try {
                len = Math.min(Integer.parseInt(headers.getOrDefault("content-length", "0")), 4096);
            } catch (NumberFormatException ignored) {
                // no body
            }
            for (int i = 0; i < len; i++) if (in.read() < 0) break;
            respond(sock.getOutputStream(), requestLine, headers);
        } catch (IOException ignored) {
            // a client that went away or never spoke
        }
    }

    private void respond(OutputStream out, String requestLine, Map<String, String> headers) throws IOException {
        String[] parts = requestLine.split(" ");
        if (parts.length < 2) {
            send(out, 400, "text/plain", "bad request", null);
            return;
        }
        String method = parts[0], target = parts[1];
        // Only a page on this very address may drive it: not another host name (DNS rebinding), not another site's form.
        if (!loopbackHost(headers.get("host")) || (headers.containsKey("origin") && !loopbackOrigin(headers.get("origin")))) {
            send(out, 403, "text/plain", "forbidden", null);
            return;
        }
        if (!method.equals("GET") && !method.equals("POST")) {
            send(out, 405, "text/plain", "GET or POST only", "Allow: GET, POST\r\n");
            return;
        }
        String path = target, query = "";
        int q = target.indexOf('?');
        if (q >= 0) {
            path = target.substring(0, q);
            query = target.substring(q + 1);
        }
        boolean json = query.contains("json=1");
        Map<String, Object> reply = null;
        switch (path) {
            case "/":
                send(out, 200, "text/html; charset=utf-8", page(), null);
                return;
            case "/status":
                send(out, 200, "application/json", Json.write(fullStatus()), null);
                return;
            case "/favicon.ico":
                send(out, 204, "text/plain", "", null);
                return;
            case "/update/check":
                if (!updatesOn(out)) return;
                reply = updater.check();
                break;
            case "/update":
                if (!method.equals("POST")) {
                    send(out, 405, "text/plain", "POST only", "Allow: POST\r\n");
                    return;
                }
                if (!updatesOn(out)) return;
                reply = updater.start(query.contains("force=1"));
                break;
            case "/pause": control.pause(); break;
            case "/resume": control.resume(); break;
            case "/toggle": control.toggle(); break;
            case "/stop": control.stop(); break;
            default:
                send(out, 404, "text/plain", "not found", null);
                return;
        }
        String accept = headers.getOrDefault("accept", "");
        if (!json && accept.contains("text/html")) send(out, 303, "text/plain", "ok", "Location: /\r\n");
        else send(out, 200, "application/json", Json.write(reply != null ? reply : fullStatus()), null);
    }

    static boolean loopbackHost(String host) {
        if (host == null) return true; // HTTP/1.0 clients
        String h = host.trim().toLowerCase(Locale.US);
        if (h.startsWith("[")) h = h.substring(0, h.indexOf(']') + 1);
        else if (h.contains(":")) h = h.substring(0, h.indexOf(':'));
        return h.equals("127.0.0.1") || h.equals("localhost") || h.equals("[::1]");
    }

    static boolean loopbackOrigin(String origin) {
        try {
            String host = URI.create(origin.trim()).getHost();
            return host != null && (host.equals("127.0.0.1") || host.equals("localhost") || host.equals("[::1]"));
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    private volatile UpdateApi updater;

    /** Turns on the /update endpoints and the update buttons on the page. */
    public void setUpdater(UpdateApi updater) { this.updater = updater; }

    private Map<String, Object> fullStatus() {
        Map<String, Object> m = control.status(url());
        UpdateApi u = updater;
        if (u != null) m.put("update", u.status());
        return m;
    }

    private boolean updatesOn(OutputStream out) throws IOException {
        UpdateApi u = updater;
        if (u != null && u.configured()) return true;
        send(out, 409, "application/json", "{\"error\":\"updates are off: set updateUrl in config.json\"}", null);
        return false;
    }

    private String page() {
        Control.State s = control.state();
        String detail;
        switch (s) {
            case RUNNING: detail = "Playing."; break;
            case PAUSED: detail = "Paused by you. Resume to play again."; break;
            case WAITING_FOR_APP: detail = "Waiting for " + esc(control.app()) + " to be in front."; break;
            case SCREEN_OFF: detail = "The screen is off."; break;
            default: detail = "Stopping."; break;
        }
        Map<String, Object> st = control.status(url());
        Object timing = st.get("timing");
        boolean stopping = s == Control.State.STOPPING;
        StringBuilder b = new StringBuilder(2048);
        b.append("<!doctype html><html lang=en><head><meta charset=utf-8>")
            .append("<meta name=viewport content=\"width=device-width,initial-scale=1\">")
            .append("<meta http-equiv=refresh content=3><title>aaa-daemon</title><style>")
            .append("body{font-family:system-ui,sans-serif;margin:0;padding:20px;background:#101418;color:#eee;max-width:480px;margin:auto}")
            .append("h1{font-size:15px;color:#9ab;margin:0 0 12px;font-weight:600}")
            .append(".state{font-size:34px;font-weight:700;margin:8px 0}")
            .append(".RUNNING{color:#4ade80}.PAUSED{color:#fbbf24}.WAITING_FOR_APP{color:#60a5fa}.SCREEN_OFF{color:#9ca3af}.STOPPING{color:#f87171}")
            .append("dl{display:grid;grid-template-columns:auto 1fr;gap:6px 14px;margin:18px 0;font-size:15px}dt{color:#9ab}dd{margin:0;word-break:break-all}")
            .append("form{margin:12px 0}button{width:100%;font-size:24px;padding:22px;border:0;border-radius:14px;color:#fff;font-weight:700}")
            .append(".go{background:#16a34a}.hold{background:#d97706}.stop{background:#b91c1c}.sec{background:#334155;font-size:18px;padding:16px}button:disabled{opacity:.4}")
            .append("</style></head><body><h1>aaa-daemon</h1><div class=\"state ").append(s.name()).append("\">")
            .append(s.name().replace('_', ' ')).append("</div><div>").append(detail).append("</div><dl>")
            .append("<dt>Mode</dt><dd>").append(esc(String.valueOf(st.get("mode")))).append("</dd>")
            .append("<dt>App</dt><dd>").append(st.get("app") == null ? "any" : esc((String) st.get("app"))).append("</dd>")
            .append("<dt>In front</dt><dd>").append(st.get("foreground") == null ? "-" : esc((String) st.get("foreground"))).append("</dd>")
            .append("<dt>Timing</dt><dd>").append(timing == null ? "-" : timing + " s").append("</dd>")
            .append("<dt>Version</dt><dd>").append(esc(String.valueOf(st.get("version")))).append("</dd>")
            .append(updateRows()).append("</dl>")
            .append("<form method=post action=").append(control.manualPaused() ? "/resume" : "/pause").append("><button class=")
            .append(control.manualPaused() ? "go" : "hold").append(stopping ? " disabled" : "").append(">")
            .append(control.manualPaused() ? "Resume" : "Pause").append("</button></form>")
            .append(updateButtons())
            .append("<form method=post action=/stop onsubmit=\"return confirm('Stop the daemon?')\"><button class=stop")
            .append(stopping ? " disabled" : "").append(">Stop</button></form></body></html>");
        return b.toString();
    }

    private String updateRows() {
        UpdateApi u = updater;
        if (u == null || !u.configured()) return "<dt>Update</dt><dd>off (no updateUrl in config.json)</dd>";
        Map<String, Object> s = u.status();
        StringBuilder b = new StringBuilder("<dt>Update</dt><dd>").append(esc(String.valueOf(s.get("message")))).append("</dd>");
        if (s.get("lastUpdate") != null) b.append("<dt>Last update</dt><dd>").append(esc(String.valueOf(s.get("lastUpdate")))).append("</dd>");
        return b.toString();
    }

    private String updateButtons() {
        UpdateApi u = updater;
        if (u == null || !u.configured()) return "";
        Map<String, Object> s = u.status();
        String phase = String.valueOf(s.get("phase"));
        boolean busy = phase.equals("downloading") || phase.equals("installing") || phase.equals("restarting");
        StringBuilder b = new StringBuilder("<form method=post action=/update/check><button class=sec").append(busy ? " disabled" : "")
            .append(">Check for update</button></form>");
        if (Boolean.TRUE.equals(s.get("available")) || Boolean.TRUE.equals(s.get("configChanged"))) {
            b.append("<form method=post action=/update><button class=go").append(busy ? " disabled" : "").append(">Update")
                .append(Boolean.TRUE.equals(s.get("available")) ? " to " + esc(String.valueOf(s.get("remoteVersion"))) : " config").append("</button></form>");
        }
        return b.toString();
    }

    private static String esc(String s) {
        return s == null ? "" : s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;");
    }

    private static String line(InputStream in) throws IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        int c;
        while ((c = in.read()) >= 0) {
            if (c == '\n') break;
            if (c != '\r') b.write(c);
            if (b.size() > 8192) break;
        }
        if (c < 0 && b.size() == 0) return null;
        return new String(b.toByteArray(), StandardCharsets.ISO_8859_1);
    }

    private static void send(OutputStream out, int code, String type, String body, String extra) throws IOException {
        String reason;
        switch (code) {
            case 200: reason = "OK"; break;
            case 204: reason = "No Content"; break;
            case 303: reason = "See Other"; break;
            case 400: reason = "Bad Request"; break;
            case 403: reason = "Forbidden"; break;
            case 404: reason = "Not Found"; break;
            case 405: reason = "Method Not Allowed"; break;
            default: reason = "Error"; break;
        }
        byte[] data = body.getBytes(StandardCharsets.UTF_8);
        String head = "HTTP/1.1 " + code + " " + reason + "\r\nContent-Type: " + type + "\r\nContent-Length: " + data.length
            + "\r\nCache-Control: no-store\r\nConnection: close\r\n" + (extra == null ? "" : extra) + "\r\n";
        out.write(head.getBytes(StandardCharsets.ISO_8859_1));
        out.write(data);
        out.flush();
    }
}
