package com.aaa.daemon.core;

import java.io.BufferedReader;
import java.io.Closeable;
import java.io.FileInputStream;
import java.io.InputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.LongSupplier;

/**
 * Pause/resume with Volume Down three times. It reads the key device file directly (raw input_event records); It reads key events from getevent, which sleeps in the kernel until a
 * key is pressed (no polling). It asks "getevent -lp" which devices have a Volume Down key and listens to just those;
 * if that finds none it listens to all devices; if getevent cannot be used at all it says so and turns itself off.
 * Nothing here can crash the daemon.
 */
public final class VolumeToggle implements Closeable {
    public interface Spawner {
        java.lang.Process spawn(String... command) throws IOException;
    }

    /** Opens an input device for reading. The default opens the file itself. */
    public interface DeviceOpener {
        InputStream open(String path) throws IOException;
    }

    public static final class Discovery {
        public final Map<String, String> devices = new LinkedHashMap<>();
        public String problem;
    }

    private final Control control;
    private final Spawner spawner;
    private final DeviceOpener opener;
    private final boolean bits64;
    private final List<InputStream> streams = new CopyOnWriteArrayList<>();
    private final List<Direct> directs = new CopyOnWriteArrayList<>();
    private final StepRunner.Log log;
    private final LongSupplier clockMs;
    private final VolumeHotkey hotkey;
    /** Called for every Volume Up/Down key event seen (probe diagnostics). */
    public volatile Consumer<GeteventParser.KeyEvent> keySink;
    long startupMs = 1500, restartMs = 5000;
    private volatile boolean closed;
    private volatile String status = "starting";
    private final List<java.lang.Process> procs = new CopyOnWriteArrayList<>();
    private final List<Reader> readers = new CopyOnWriteArrayList<>();
    private Thread thread;

    public VolumeToggle(Control control, Spawner spawner, StepRunner.Log log, LongSupplier clockMs) {
        this(control, spawner, path -> new FileInputStream(path), InputEventParser.is64Bit(), log, clockMs);
    }

    public VolumeToggle(Control control, Spawner spawner, DeviceOpener opener, boolean bits64, StepRunner.Log log, LongSupplier clockMs) {
        this.control = control;
        this.opener = opener;
        this.bits64 = bits64;
        this.spawner = spawner;
        this.log = log;
        this.clockMs = clockMs;
        this.hotkey = new VolumeHotkey(() -> log.line("volume-toggle: 3x Vol Down -> " + control.toggle()));
    }

    /** "listening on ...", "disabled: reason" or "starting". */
    public String status() { return status; }

    public void start() {
        thread = new Thread(this::run, "aaa-volume-toggle");
        thread.setDaemon(true);
        thread.start();
    }

    @Override public void close() {
        closed = true;
        for (java.lang.Process p : procs) p.destroy();
        for (InputStream in : streams) {
            try {
                in.close(); // unblocks a thread waiting in read()
            } catch (IOException | RuntimeException ignored) {
                // closing
            }
        }
        Thread t = thread;
        if (t != null) t.interrupt();
    }

    /** Runs "getevent -lp" and reports the devices with a Volume Down key, and the first sign of a permission problem. */
    public static Discovery discover(Spawner spawner) {
        Discovery d = new Discovery();
        java.lang.Process p = null;
        try {
            p = spawner.spawn("getevent", "-lp");
            StringBuilder all = new StringBuilder();
            try (BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = r.readLine()) != null) {
                    all.append(line).append('\n');
                    if (d.problem == null && GeteventParser.looksDenied(line)) d.problem = line.trim();
                }
            }
            d.devices.putAll(GeteventParser.volumeDevices(all.toString()));
            if (d.devices.isEmpty() && d.problem == null) {
                d.problem = all.length() == 0 ? "getevent -lp printed nothing" : "no input device lists KEY_VOLUMEDOWN";
            }
        } catch (IOException | RuntimeException e) {
            d.problem = e.toString();
        } finally {
            if (p != null) p.destroy();
        }
        return d;
    }

    private void run() {
        try {
            for (int attempt = 0; attempt < 4 && !closed; attempt++) {
                if (!connect()) return;
                for (Reader r : readers) r.ended.await();
                for (Direct r : directs) r.ended.await();
                if (closed) return;
                log.line("volume-toggle: the input reader ended, restarting");
                status = "restarting";
                Thread.sleep(restartMs);
            }
            if (!closed) {
                status = "disabled: the input reader kept ending";
                log.line("volume-toggle: giving up, the input reader kept ending (the web page still works)");
            }
        } catch (InterruptedException e) {
            // closing
        } catch (RuntimeException e) {
            status = "disabled: " + e;
            log.line("volume-toggle: stopped (" + e + ")");
        }
    }

    /** Starts the readers. False when nothing could be listened to; it has said why. */
    private boolean connect() throws InterruptedException {
        Discovery d = discover(spawner);
        for (InputStream in : streams) {
            try {
                in.close();
            } catch (IOException | RuntimeException ignored) {
                // closing
            }
        }
        streams.clear();
        directs.clear();
        String why;
        if (!d.devices.isEmpty()) {
            // Read the device files directly: getevent's stdout is block-buffered when it is a pipe, so its lines
            // would be held back. A raw read returns each event as it happens.
            StringBuilder direct = new StringBuilder();
            StringBuilder failed = new StringBuilder();
            for (Map.Entry<String, String> e : d.devices.entrySet()) {
                try {
                    InputStream in = opener.open(e.getKey());
                    streams.add(in);
                    Direct dr = new Direct(in);
                    directs.add(dr);
                    Thread t = new Thread(dr, "aaa-input");
                    t.setDaemon(true);
                    t.start();
                    direct.append(direct.length() > 0 ? ", " : "").append(e.getKey()).append(" [").append(e.getValue()).append("]");
                } catch (IOException | RuntimeException ex) {
                    failed.append(failed.length() > 0 ? "; " : "").append(e.getKey()).append(": ").append(ex);
                }
            }
            if (!directs.isEmpty()) {
                status = "listening directly on " + direct;
                log.line("volume-toggle: listening directly on " + direct + " (3x Vol Down)" + (bits64 ? "" : " [32-bit records]"));
                if (failed.length() > 0) log.line("volume-toggle: could not open " + failed);
                return true;
            }
            log.line("volume-toggle: could not open the device file directly (" + failed + "), falling back to getevent -l");
            List<String[]> cmds = new ArrayList<>();
            StringBuilder names = new StringBuilder();
            for (Map.Entry<String, String> e : d.devices.entrySet()) {
                cmds.add(new String[] {"getevent", "-l", e.getKey()});
                names.append(direct.length() > 0 ? ", " : "").append(e.getKey()).append(" [").append(e.getValue()).append("]");
            }
            why = startReaders(cmds);
            if (why == null) return listening(names.toString());
            log.line("volume-toggle: getevent unavailable (" + why + "), falling back to getevent -l on all devices");
        } else {
            log.line("volume-toggle: getevent -lp found no Volume Down device (" + d.problem + "), falling back to getevent -l on all devices");
        }
        List<String[]> all = new ArrayList<>();
        all.add(new String[] {"getevent", "-l"});
        why = startReaders(all);
        if (why == null) return listening("all input devices");
        if (closed) return false;
        status = "disabled: " + why;
        log.line("volume-toggle: getevent unavailable (" + why + "), volume toggle disabled (the web page still works)");
        return false;
    }

    private final class Direct implements Runnable {
        final InputStream in;
        final CountDownLatch ended = new CountDownLatch(1);

        Direct(InputStream in) { this.in = in; }

        @Override public void run() {
            InputEventParser parser = new InputEventParser(bits64);
            byte[] chunk = new byte[parser.recordSize() * 16];
            try {
                int n;
                while ((n = in.read(chunk)) >= 0) {
                    parser.feed(chunk, n, (type, code, value) -> {
                        GeteventParser.KeyEvent k = InputEventParser.key(type, code, value);
                        if (k != null) handle(k);
                    });
                }
            } catch (IOException | RuntimeException e) {
                // closed, or the device went away
            } finally {
                ended.countDown();
            }
        }
    }

    /** A volume key event from either reader. */
    private void handle(GeteventParser.KeyEvent k) {
        Consumer<GeteventParser.KeyEvent> sink = keySink;
        if (sink != null && k.isVolume()) sink.accept(k);
        if (k.isVolumeDown() && k.action == GeteventParser.Action.DOWN) hotkey.onDown(clockMs.getAsLong());
    }

    private boolean listening(String where) {
        status = "listening on " + where;
        log.line("volume-toggle: listening via getevent (3x Vol Down) on " + where);
        return true;
    }

    /** Spawns one reader per command. Returns null when at least one survived startup, else why not. */
    private String startReaders(List<String[]> commands) throws InterruptedException {
        for (java.lang.Process p : procs) p.destroy();
        procs.clear();
        readers.clear();
        for (InputStream in : streams) {
            try {
                in.close();
            } catch (IOException | RuntimeException ignored) {
                // closing
            }
        }
        streams.clear();
        directs.clear();
        String problem = null;
        for (String[] cmd : commands) {
            try {
                java.lang.Process p = spawner.spawn(cmd);
                procs.add(p);
                Reader r = new Reader(p);
                readers.add(r);
                Thread t = new Thread(r, "aaa-getevent");
                t.setDaemon(true);
                t.start();
            } catch (IOException | RuntimeException e) {
                problem = e.toString();
            }
        }
        if (readers.isEmpty()) return problem != null ? problem : "nothing to run";
        // A healthy getevent blocks; a broken one exits at once. Wait for either.
        long end = System.nanoTime() + startupMs * 1_000_000L;
        while (System.nanoTime() < end) {
            boolean any = false;
            for (Reader r : readers) if (r.ended.getCount() > 0) any = true;
            if (!any) break;
            Thread.sleep(10);
        }
        boolean anyAlive = false;
        for (Reader r : readers) if (r.ended.getCount() > 0) anyAlive = true;
        if (anyAlive) return null;
        for (Reader r : readers) if (r.problem != null) return r.problem;
        return problem != null ? problem : "getevent exited at once";
    }

    private final class Reader implements Runnable {
        final java.lang.Process p;
        final CountDownLatch ended = new CountDownLatch(1);
        volatile String problem;

        Reader(java.lang.Process p) { this.p = p; }

        @Override public void run() {
            try (BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = r.readLine()) != null) {
                    GeteventParser.KeyEvent k = GeteventParser.parseKey(line);
                    if (k != null) {
                        handle(k);
                    } else if (problem == null && GeteventParser.looksDenied(line)) {
                        problem = line.trim();
                    }
                }
            } catch (IOException | RuntimeException e) {
                if (!closed) problem = e.toString();
            } finally {
                ended.countDown();
            }
        }
    }
}
