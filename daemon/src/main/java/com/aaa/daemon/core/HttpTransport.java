package com.aaa.daemon.core;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Map;

/** GET over HTTP(S) with short timeouts. A non-200 answer is an IOException that says the status and the server's short reason. */
public final class HttpTransport implements Updater.Transport {
    @Override public InputStream open(String url, Map<String, String> headers) throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(8000);
        c.setReadTimeout(20000);
        c.setInstanceFollowRedirects(false);
        c.setRequestProperty("Accept", "*/*");
        for (Map.Entry<String, String> h : headers.entrySet()) c.setRequestProperty(h.getKey(), h.getValue());
        int code = c.getResponseCode();
        if (code != 200) {
            String body = "";
            InputStream err = c.getErrorStream();
            if (err != null) {
                ByteArrayOutputStream b = new ByteArrayOutputStream();
                byte[] buf = new byte[256];
                int n = err.read(buf);
                if (n > 0) b.write(buf, 0, n);
                body = new String(b.toByteArray(), StandardCharsets.UTF_8).trim();
            }
            c.disconnect();
            throw new IOException("HTTP " + code + (body.isEmpty() ? "" : " " + body));
        }
        return c.getInputStream();
    }
}
