package com.aaa.daemon.core;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/**
 * Updates the daemon from a Mac (or any machine) running serve_update.sh: fetch the signed manifest, compare
 * versions, download, verify sha256, back up and swap atomically, then hand over to relaunch.sh and exit.
 * Nothing runs on its own: only check() and start() do anything, and only when config has updateUrl.
 */
public final class Updater implements UpdateApi {
    public interface Transport {
        InputStream open(String url, Map<String, String> headers) throws IOException;
    }

    public interface Launcher {
        void launch(File script) throws IOException;
    }

    private final Control control;
    private final String mode;
    private final Supplier<Map<String, Object>> config;
    private final File dir, jar, configFile;
    private final List<String> launchWords;
    private final StepRunner.Log log;

    // Replaceable for tests.
    public String version = BuildInfo.VERSION;
    public Transport transport = new HttpTransport();
    public Launcher launcher = Updater::launchDetached;
    public Runnable exiter = Updater::exitSoon;
    public LongSupplier clockSeconds = () -> System.currentTimeMillis() / 1000;
    public int readySeconds = 30;
    public long pid = android_pid();

    private final AtomicBoolean busy = new AtomicBoolean();
    private volatile String phase = "idle", message = "";
    private volatile String remoteVersion;
    private volatile boolean available, configChanged;
    private volatile long checkedAt;

    /**
     * @param config the flattened mode config; read on every call so edits apply without a restart
     * @param launchWords the command that starts the daemon, e.g. app_process / --nice-name=aaa-daemon com.aaa.daemon.Main --config ...
     */
    public Updater(Control control, Supplier<Map<String, Object>> config, String mode, File dir, File jar, File configFile, List<String> launchWords, StepRunner.Log log) {
        this.control = control;
        this.config = config;
        this.mode = mode;
        this.dir = dir;
        this.jar = jar;
        this.configFile = configFile;
        this.launchWords = launchWords;
        this.log = log;
    }

    private static long android_pid() {
        try {
            return Long.parseLong(new File("/proc/self").getCanonicalFile().getName());
        } catch (IOException | NumberFormatException e) {
            return -1;
        }
    }

    @Override public boolean configured() {
        try {
            return Config.updateUrl(config.get()) != null;
        } catch (IllegalArgumentException e) {
            return true; // set, but wrong: status() says what is wrong
        }
    }

    @Override public Map<String, Object> status() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("configured", configured());
        m.put("version", version);
        m.put("phase", phase);
        m.put("message", message);
        try {
            m.put("server", Config.updateUrl(config.get()));
        } catch (IllegalArgumentException e) {
            m.put("server", null);
        }
        m.put("checkedAt", checkedAt == 0 ? null : (Object) Long.valueOf(checkedAt));
        m.put("remoteVersion", remoteVersion);
        m.put("available", available);
        m.put("configChanged", configChanged);
        m.put("lastUpdate", lastResult());
        return m;
    }

    /** The first line of update-result, left by relaunch.sh, or null. */
    public String lastResult() {
        try {
            File f = new File(dir, "update-result");
            if (!f.exists()) return null;
            List<String> lines = Files.readAllLines(f.toPath(), StandardCharsets.UTF_8);
            return lines.isEmpty() ? null : lines.get(0).trim();
        } catch (IOException e) {
            return null;
        }
    }

    @Override public Map<String, Object> check() {
        if (busy.get()) return status();
        fetchManifest();
        return status();
    }

    @Override public Map<String, Object> start(final boolean force) {
        if (!busy.compareAndSet(false, true)) {
            Map<String, Object> m = status();
            m.put("started", false);
            return m;
        }
        final UpdateManifest m;
        try {
            m = fetchManifest();
        } catch (RuntimeException e) {
            busy.set(false);
            throw e;
        }
        boolean jarChanged = m != null && (force || Version.compare(m.version, version) > 0);
        boolean cfgChanged = m != null && configChanged;
        if (m == null || (!jarChanged && !cfgChanged)) {
            busy.set(false);
            Map<String, Object> s = status();
            s.put("started", false);
            return s;
        }
        final boolean fj = jarChanged, fc = cfgChanged;
        phase = "downloading";
        message = "downloading " + m.version + "...";
        Thread t = new Thread(() -> apply(m, fj, fc), "aaa-update");
        t.setDaemon(true);
        t.start();
        Map<String, Object> s = status();
        s.put("started", true);
        return s;
    }

    /** Asks the server for the manifest; sets the check fields and message. Null when it could not be had or trusted. */
    private UpdateManifest fetchManifest() {
        phase = "checking";
        UpdateManifest m = null;
        try {
            String url = Config.updateUrl(config.get());
            if (url == null) throw new IOException("updateUrl is not set in config.json");
            String token = token();
            String text = new String(readAll(get(url, "/manifest.json", token, 1 << 20)), StandardCharsets.UTF_8);
            m = UpdateManifest.parse(text);
            if (!m.verify(token)) throw new IOException("the manifest's signature is wrong: the token here and on the server differ, or the reply was tampered with");
            remoteVersion = m.version;
            configChanged = m.configSha256 != null && configFile.exists() && !FileOps.verify(configFile, m.configSha256);
            available = Version.compare(m.version, version) > 0;
            if (available) message = "update available: " + m.version + " (running " + version + ")";
            else if (Version.compare(m.version, version) == 0) message = "up to date (" + version + ")";
            else message = "the server has " + m.version + ", older than " + version + "; use force to go back";
            if (configChanged) message += "; config.json differs from the server's";
            checkedAt = clockSeconds.getAsLong();
        } catch (IOException | IllegalArgumentException e) {
            m = null;
            available = false;
            configChanged = false;
            message = "check failed: " + friendly(e);
        }
        phase = m == null ? "failed" : "idle";
        log.line("update: " + message);
        return m;
    }

    private static String friendly(Exception e) {
        String s = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
        if (s.startsWith("HTTP 401")) return "the server refused the token (HTTP 401): " + s.substring(8).trim();
        if (e instanceof java.net.ConnectException || e instanceof java.net.SocketTimeoutException || e instanceof java.net.UnknownHostException) {
            return "cannot reach the update server (" + s + ")";
        }
        return s;
    }

    private String token() throws IOException {
        File f = new File(Config.updateTokenFile(config.get(), dir));
        if (!f.isFile()) throw new IOException("no update token at " + f.getPath() + " (run_on_device.sh --push-update-token)");
        String t = new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8).trim();
        if (t.length() < 16) throw new IOException("the update token in " + f.getName() + " is too short");
        return t;
    }

    private InputStream get(String base, String path, String token, long cap) throws IOException {
        long ts = clockSeconds.getAsLong();
        Map<String, String> h = new LinkedHashMap<>();
        h.put("X-AAA-Time", Long.toString(ts));
        h.put("X-AAA-Auth", UpdateManifest.signRequest(token, "GET", path, ts));
        h.put("X-AAA-Version", version);
        return transport.open(base + path, h);
    }

    private static byte[] readAll(InputStream in) throws IOException {
        try (InputStream i = in) {
            java.io.ByteArrayOutputStream b = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = i.read(buf)) > 0) {
                b.write(buf, 0, n);
                if (b.size() > (1 << 20)) throw new IOException("the manifest is too large");
            }
            return b.toByteArray();
        }
    }

    private void download(String path, File dest, long size, String sha) throws IOException {
        String token = token();
        String base = Config.updateUrl(config.get());
        try (InputStream in = get(base, path, token, size); OutputStream out = new FileOutputStream(dest)) {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] buf = new byte[65536];
            long total = 0;
            int n;
            while ((n = in.read(buf)) > 0) {
                total += n;
                if (total > size) throw new IOException(path + " is larger than the manifest says");
                md.update(buf, 0, n);
                out.write(buf, 0, n);
            }
            out.flush();
            if (total != size) throw new IOException(path + " is " + total + " bytes, the manifest says " + size);
            if (!FileOps.hex(md.digest()).equalsIgnoreCase(sha)) throw new IOException(path + " does not match its sha256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static boolean looksLikeJar(File f) throws IOException {
        try (FileInputStream in = new FileInputStream(f)) {
            byte[] h = new byte[4];
            return in.read(h) == 4 && h[0] == 'P' && h[1] == 'K' && h[2] == 3 && h[3] == 4;
        }
    }

    /** A downloaded config must parse, pass the same checks as at start-up, and keep the same updateUrl. */
    private void checkNewConfig(File f) throws IOException {
        Map<String, Object> cur = config.get();
        try {
            Map<String, Object> root = Config.load(f);
            Map<String, Object> flat = Config.flatten(root, mode);
            Config.checkSteps(mode, flat);
            String a = Config.updateUrl(flat), b = Config.updateUrl(cur);
            if (a == null || !a.equals(b)) throw new IllegalArgumentException("it would change updateUrl, which could cut this phone off from updates");
        } catch (IllegalArgumentException e) {
            throw new IOException("the new config.json is rejected: " + e.getMessage());
        }
    }

    private void apply(UpdateManifest m, boolean jarChanged, boolean cfgChanged) {
        boolean wasPaused = control.manualPaused();
        control.pause();
        File jarNew = new File(dir, jar.getName() + ".new"), jarBak = new File(dir, jar.getName() + ".bak");
        File cfgNew = new File(dir, configFile.getName() + ".new"), cfgBak = new File(dir, configFile.getName() + ".bak");
        boolean jarInstalled = false, cfgInstalled = false, restarting = false;
        try {
            if (jarChanged) {
                phase = "downloading";
                message = "downloading " + m.version + " (" + (m.size / 1024) + " KB)...";
                log.line("update: " + message);
                download("/aaa-daemon.jar", jarNew, m.size, m.sha256);
                if (!looksLikeJar(jarNew)) throw new IOException("the download is not a jar");
            }
            if (cfgChanged) {
                download("/config.json", cfgNew, m.configSize, m.configSha256);
                checkNewConfig(cfgNew);
            }
            phase = "installing";
            message = "installing " + (jarChanged ? m.version : "config.json") + "...";
            log.line("update: " + message);
            if (cfgChanged) {
                FileOps.install(cfgNew, configFile, cfgBak);
                cfgInstalled = true;
            }
            if (jarChanged) {
                FileOps.install(jarNew, jar, jarBak);
                jarInstalled = true;
                File script = new File(dir, "relaunch.sh");
                String launch = RelaunchScript.command(launchWords);
                Files.write(script.toPath(), RelaunchScript.build(dir, jar, cfgInstalled ? configFile : null, pid, launch, readySeconds, m.version)
                    .getBytes(StandardCharsets.UTF_8));
                phase = "restarting";
                message = "restarting as " + m.version + "...";
                log.line("update: " + message);
                restarting = true;
                launcher.launch(script);
                exiter.run();
                return;
            }
            phase = "idle";
            configChanged = false;
            message = "config.json updated; it reloads by itself";
            log.line("update: " + message);
        } catch (IOException | RuntimeException e) {
            restarting = false;
            String undo = "";
            try {
                if (jarInstalled) FileOps.rollback(jar, jarBak);
                if (cfgInstalled) FileOps.rollback(configFile, cfgBak);
            } catch (IOException e2) {
                undo = " (and the rollback failed: " + e2.getMessage() + ")";
            }
            phase = "failed";
            message = "update failed: " + (e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()) + undo;
            log.line("update: " + message);
        } finally {
            jarNew.delete();
            cfgNew.delete();
            if (!restarting) {
                if (!wasPaused) control.resume();
                busy.set(false);
            }
        }
    }

    private static void launchDetached(File script) throws IOException {
        String s = RelaunchScript.quote(script.getPath());
        String cmd = "if command -v setsid >/dev/null 2>&1; then setsid nohup sh " + s + " >/dev/null 2>&1 < /dev/null & "
            + "else nohup sh " + s + " >/dev/null 2>&1 < /dev/null & fi";
        new ProcessBuilder("sh", "-c", cmd).redirectErrorStream(true).start();
    }

    private static void exitSoon() {
        try {
            Thread.sleep(500); // let the HTTP reply go out
        } catch (InterruptedException ignored) {
            // exiting anyway
        }
        System.exit(0);
    }

    /** The words of the original command line, for relaunching: the app_process prefix plus the daemon's own args. */
    public static List<String> launchWords(String[] args) {
        List<String> w = new ArrayList<>();
        w.add("app_process");
        w.add("/");
        w.add("--nice-name=aaa-daemon");
        w.add("com.aaa.daemon.Main");
        for (String a : args) w.add(a);
        return w;
    }
}
