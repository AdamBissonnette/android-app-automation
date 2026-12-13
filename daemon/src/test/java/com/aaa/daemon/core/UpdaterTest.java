package com.aaa.daemon.core;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.net.ConnectException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public class UpdaterTest {
    static final String TOKEN = "test-token-0123456789abcdef";
    static final long NOW = 1700000000L;
    static final String CONFIG_OLD = "{\"updateUrl\":\"http://mac:8800\",\"modes\":{\"f\":{\"defaultTapX\":1,\"defaultTapY\":1,\"steps\":[{\"name\":\"a\",\"type\":\"tap\",\"stepIdentifier\":\"x.png\"}]}},\"interval\":1}";

    @Rule public TemporaryFolder tmp = new TemporaryFolder();
    File dir, jar, cfg;
    Control control;
    Updater up;
    final List<String> lines = new ArrayList<>();
    final List<String> requests = new ArrayList<>();
    final List<Map<String, String>> headers = new ArrayList<>();
    final Map<String, byte[]> served = new HashMap<>();
    IOException failWith;
    String manifestToken = TOKEN;
    final CountDownLatch exited = new CountDownLatch(1);
    volatile File launched;
    Map<String, Object> conf = new LinkedHashMap<>();

    @Before public void setUp() throws Exception {
        dir = tmp.newFolder();
        jar = new File(dir, "aaa-daemon.jar");
        cfg = new File(dir, "config.json");
        put(jar, "old jar");
        put(cfg, CONFIG_OLD);
        put(new File(dir, "update-token"), TOKEN + "\n");
        control = new Control("f", null, () -> 0.06);
        conf.put("updateUrl", "http://mac:8800/");
        up = new Updater(control, () -> conf, "f", dir, jar, cfg, Arrays.asList("app_process", "/", "Main"), lines::add);
        up.version = "1.0.0";
        up.clockSeconds = () -> NOW;
        up.pid = 4242;
        up.transport = (url, h) -> {
            requests.add(url);
            headers.add(new HashMap<>(h));
            if (failWith != null) throw failWith;
            String path = url.substring(url.indexOf("8800") + 4);
            byte[] body = served.get(path);
            if (body == null) throw new IOException("HTTP 404 not found");
            return new ByteArrayInputStream(body);
        };
        up.launcher = f -> launched = f;
        up.exiter = exited::countDown;
    }

    static void put(File f, String text) throws IOException {
        Files.write(f.toPath(), text.getBytes(StandardCharsets.UTF_8));
    }

    static String read(File f) throws IOException {
        return new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8);
    }

    static String sha(byte[] b) throws Exception {
        return FileOps.hex(MessageDigest.getInstance("SHA-256").digest(b));
    }

    /** Offers a jar (and maybe a config) as the server would, signed with signToken. */
    void offer(String version, String jarText, String cfgText, String shaOverride) throws Exception {
        byte[] j = jarText.getBytes(StandardCharsets.UTF_8);
        String s = shaOverride != null ? shaOverride : sha(j);
        String cfgPart = "-", cfgJson = "";
        if (cfgText != null) {
            byte[] c = cfgText.getBytes(StandardCharsets.UTF_8);
            cfgPart = sha(c) + ":" + c.length;
            cfgJson = ",\"config\":{\"sha256\":\"" + sha(c) + "\",\"size\":" + c.length + "}";
            served.put("/config.json", c);
        }
        String sig = UpdateManifest.hmacHex(manifestToken, "aaa-manifest-v1\n" + version + "\n" + s + "\n" + j.length + "\n" + cfgPart);
        served.put("/manifest.json", ("{\"version\":\"" + version + "\",\"sha256\":\"" + s + "\",\"size\":" + j.length + cfgJson
            + ",\"signature\":\"" + sig + "\"}").getBytes(StandardCharsets.UTF_8));
        served.put("/aaa-daemon.jar", j);
    }

    static final String JAR2 = "PK\u0003\u0004 the new jar";

    private void awaitIdle() throws Exception {
        for (int i = 0; i < 200; i++) {
            String p = String.valueOf(up.status().get("phase"));
            if (p.equals("idle") || p.equals("failed") || p.equals("restarting")) return;
            Thread.sleep(25);
        }
        throw new AssertionError("still busy: " + up.status());
    }

    @Test public void offIsOffWithoutUpdateUrl() {
        conf.remove("updateUrl");
        assertFalse(up.configured());
        assertFalse((Boolean) up.status().get("configured"));
    }

    @Test public void checkReportsAnAvailableUpdateAndSignsTheRequest() throws Exception {
        offer("1.0.1", JAR2, null, null);
        Map<String, Object> s = up.check();
        assertEquals(true, s.get("available"));
        assertEquals("1.0.1", s.get("remoteVersion"));
        assertEquals("http://mac:8800", s.get("server"));
        assertTrue(String.valueOf(s.get("message")).contains("update available: 1.0.1"));
        assertEquals(NOW, ((Number) s.get("checkedAt")).longValue());
        assertEquals("http://mac:8800/manifest.json", requests.get(0));
        Map<String, String> h = headers.get(0);
        assertEquals(Long.toString(NOW), h.get("X-AAA-Time"));
        assertEquals(UpdateManifest.signRequest(TOKEN, "GET", "/manifest.json", NOW), h.get("X-AAA-Auth"));
        for (String v : h.values()) assertFalse("the token must not travel", v.contains(TOKEN));
        for (String l : lines) assertFalse(l.contains(TOKEN));
        assertEquals("old jar", read(jar)); // check never installs
    }

    @Test public void checkSaysUpToDateOrOlder() throws Exception {
        offer("1.0.0", JAR2, null, null);
        assertEquals(false, up.check().get("available"));
        assertTrue(String.valueOf(up.status().get("message")).contains("up to date"));
        offer("0.9.0", JAR2, null, null);
        assertEquals(false, up.check().get("available"));
        assertTrue(String.valueOf(up.status().get("message")).contains("older"));
    }

    @Test public void aManifestSignedWithAnotherTokenIsRefused() throws Exception {
        manifestToken = "an-attacker-token-0123456789";
        offer("9.9.9", JAR2, null, null);
        Map<String, Object> s = up.check();
        assertEquals(false, s.get("available"));
        assertTrue(String.valueOf(s.get("message")), String.valueOf(s.get("message")).contains("signature is wrong"));
    }

    @Test public void serverErrorsAreExplained() throws Exception {
        failWith = new IOException("HTTP 401 {\"error\":\"bad token\"}");
        assertTrue(String.valueOf(up.check().get("message")).contains("refused the token"));
        failWith = new ConnectException("Connection refused");
        assertTrue(String.valueOf(up.check().get("message")).contains("cannot reach the update server"));
        failWith = null;
        served.put("/manifest.json", "<html>".getBytes(StandardCharsets.UTF_8));
        assertTrue(String.valueOf(up.check().get("message")).contains("not JSON"));
    }

    @Test public void aMissingTokenFileIsExplained() throws Exception {
        assertTrue(new File(dir, "update-token").delete());
        offer("1.0.1", JAR2, null, null);
        assertTrue(String.valueOf(up.check().get("message")).contains("--push-update-token"));
    }

    @Test public void updatesTheJarAndHandsOverToTheRelaunchScript() throws Exception {
        offer("1.0.1", JAR2, null, null);
        Map<String, Object> s = up.start(false);
        assertEquals(true, s.get("started"));
        assertTrue(exited.await(5, TimeUnit.SECONDS));
        assertEquals(JAR2, read(jar));
        assertEquals("old jar", read(new File(dir, "aaa-daemon.jar.bak")));
        assertFalse(new File(dir, "aaa-daemon.jar.new").exists());
        assertNotNull(launched);
        String script = read(launched);
        assertTrue(script.contains("OLD=4242"));
        assertTrue(script.contains("NEWVER='1.0.1'"));
        assertTrue(script.contains("app_process") && script.contains("Main"));
        assertFalse(script.contains("CFGBAK"));
        assertEquals("restarting", up.status().get("phase"));
        assertTrue("stays paused while it restarts", control.manualPaused());
        assertEquals("http://mac:8800/aaa-daemon.jar", requests.get(requests.size() - 1));
    }

    @Test public void aWrongShaChangesNothing() throws Exception {
        offer("1.0.1", JAR2, null, "00".repeat(32));
        up.start(false);
        awaitIdle();
        assertEquals("failed", up.status().get("phase"));
        assertTrue(String.valueOf(up.status().get("message")), String.valueOf(up.status().get("message")).contains("does not match its sha256"));
        assertEquals("old jar", read(jar));
        assertFalse(new File(dir, "aaa-daemon.jar.new").exists());
        assertFalse(new File(dir, "aaa-daemon.jar.bak").exists());
        assertNull(launched);
        assertFalse("tapping resumes after a failed update", control.manualPaused());
    }

    @Test public void aFailedUpdateLeavesAManualPauseAlone() throws Exception {
        control.pause();
        offer("1.0.1", JAR2, null, "00".repeat(32));
        up.start(false);
        awaitIdle();
        assertTrue(control.manualPaused());
    }

    @Test public void aTruncatedDownloadIsRefused() throws Exception {
        offer("1.0.1", JAR2, null, null);
        served.put("/aaa-daemon.jar", "PK\u0003\u0004 short".getBytes(StandardCharsets.UTF_8));
        up.start(false);
        awaitIdle();
        assertTrue(String.valueOf(up.status().get("message")), String.valueOf(up.status().get("message")).contains("the manifest says"));
        assertEquals("old jar", read(jar));
    }

    @Test public void somethingThatIsNotAJarIsRefusedEvenWithAMatchingSha() throws Exception {
        offer("1.0.1", "<html>captive portal</html>", null, null);
        up.start(false);
        awaitIdle();
        assertTrue(String.valueOf(up.status().get("message")).contains("not a jar"));
        assertEquals("old jar", read(jar));
        assertNull(launched);
    }

    @Test public void aFailedLaunchPutsTheOldJarBack() throws Exception {
        offer("1.0.1", JAR2, null, null);
        up.launcher = f -> {
            throw new IOException("sh is missing");
        };
        up.start(false);
        awaitIdle();
        assertEquals("failed", up.status().get("phase"));
        assertEquals("old jar", read(jar));
        assertFalse(control.manualPaused());
    }

    @Test public void anOlderOrEqualServerVersionIsNotInstalledUnlessForced() throws Exception {
        offer("1.0.0", JAR2, null, null);
        assertEquals(false, up.start(false).get("started"));
        assertEquals("old jar", read(jar));
        assertEquals(true, up.start(true).get("started"));
        assertTrue(exited.await(5, TimeUnit.SECONDS));
        assertEquals(JAR2, read(jar));
    }

    @Test public void aConfigOnlyUpdateNeedsNoRestart() throws Exception {
        String newCfg = "{\"updateUrl\":\"http://mac:8800\",\"modes\":{\"f\":{\"defaultTapX\":1,\"defaultTapY\":1,\"steps\":[{\"name\":\"a\",\"type\":\"tap\",\"stepIdentifier\":\"x.png\"}]}},\"interval\":2}";
        offer("1.0.0", JAR2, newCfg, null);
        Map<String, Object> s = up.check();
        assertEquals(false, s.get("available"));
        assertEquals(true, s.get("configChanged"));
        assertEquals(true, up.start(false).get("started"));
        awaitIdle();
        assertEquals(newCfg, read(cfg));
        assertEquals(CONFIG_OLD, read(new File(dir, "config.json.bak")));
        assertEquals("old jar", read(jar));
        assertNull(launched);
        assertFalse(control.manualPaused());
        assertEquals(false, up.status().get("configChanged"));
    }

    @Test public void aConfigThatDropsUpdateUrlIsRefused() throws Exception {
        offer("1.0.1", JAR2, "{\"modes\":{\"f\":{\"defaultTapX\":1,\"defaultTapY\":1,\"steps\":[{\"name\":\"a\",\"type\":\"tap\",\"stepIdentifier\":\"x.png\"}]}}}", null);
        up.start(false);
        awaitIdle();
        assertTrue(String.valueOf(up.status().get("message")), String.valueOf(up.status().get("message")).contains("updateUrl"));
        assertEquals(CONFIG_OLD, read(cfg));
        assertEquals("old jar", read(jar));
    }

    @Test public void aBrokenConfigIsRefused() throws Exception {
        offer("1.0.1", JAR2, "{\"updateUrl\":\"http://mac:8800\",\"modes\":{}}", null);
        up.start(false);
        awaitIdle();
        assertTrue(String.valueOf(up.status().get("message")).contains("new config.json is rejected"));
        assertEquals(CONFIG_OLD, read(cfg));
        assertEquals("old jar", read(jar));
    }

    @Test public void aJarAndConfigUpdateTogetherAndRelaunchRestoresBoth() throws Exception {
        String newCfg = "{\"updateUrl\":\"http://mac:8800\",\"modes\":{\"f\":{\"defaultTapX\":1,\"defaultTapY\":1,\"steps\":[{\"name\":\"a\",\"type\":\"tap\",\"stepIdentifier\":\"x.png\"}]}},\"interval\":3}";
        offer("1.0.1", JAR2, newCfg, null);
        up.start(false);
        assertTrue(exited.await(5, TimeUnit.SECONDS));
        assertEquals(newCfg, read(cfg));
        assertEquals(JAR2, read(jar));
        assertTrue(read(launched).contains("CFGBAK"));
    }

    @Test public void lastResultComesFromTheFileTheScriptLeaves() throws Exception {
        assertNull(up.lastResult());
        put(new File(dir, "update-result"), "2026-12-13 10:00:00 ok: now running 1.0.0\nmore\n");
        assertEquals("2026-12-13 10:00:00 ok: now running 1.0.0", up.lastResult());
        assertEquals("2026-12-13 10:00:00 ok: now running 1.0.0", up.status().get("lastUpdate"));
    }

    @Test public void launchWordsStartWithAppProcess() {
        assertEquals(Arrays.asList("app_process", "/", "--nice-name=aaa-daemon", "com.aaa.daemon.Main", "--mode", "f"),
            Updater.launchWords(new String[] {"--mode", "f"}));
    }
}
