package com.aaa.daemon.core;

import java.io.File;
import java.io.IOException;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;

/** DIR/ready: "pid version", written once this process answers on its own /status. The relaunch script waits for it. */
public final class ReadyMarker {
    private ReadyMarker() {}

    public static void write(File dir, long pid, String version) throws IOException {
        File tmp = new File(dir, "ready.tmp");
        Files.write(tmp.toPath(), (pid + " " + version + "\n").getBytes(StandardCharsets.UTF_8));
        Files.move(tmp.toPath(), new File(dir, "ready").toPath(), StandardCopyOption.ATOMIC_MOVE);
    }

    /** Polls http://127.0.0.1:port/status until it answers 200, up to timeoutMs. */
    public static boolean awaitStatus(int port, long timeoutMs) {
        long end = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < end) {
            try {
                HttpURLConnection c = (HttpURLConnection) new URL("http://127.0.0.1:" + port + "/status").openConnection();
                c.setConnectTimeout(1000);
                c.setReadTimeout(2000);
                c.setRequestProperty("Accept", "application/json");
                int code = c.getResponseCode();
                c.disconnect();
                if (code == 200) return true;
            } catch (IOException ignored) {
                // not up yet
            }
            try {
                Thread.sleep(250);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
        return false;
    }
}
