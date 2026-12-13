package com.aaa.daemon;

import android.os.Build;
import android.os.Looper;
import com.aaa.daemon.core.BuildInfo;
import com.aaa.daemon.core.CaptureSupervisor;
import com.aaa.daemon.core.Config;
import com.aaa.daemon.core.Control;
import com.aaa.daemon.core.ControlServer;
import com.aaa.daemon.core.ReadyMarker;
import com.aaa.daemon.core.StepRunner;
import com.aaa.daemon.core.Updater;
import java.io.File;
import java.io.FileWriter;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.Random;

/**
 * aaa-daemon: the Python runner's step loop, on the phone, as the shell user.
 *
 *   CLASSPATH=/data/local/tmp/aaa/aaa-daemon.jar app_process / --nice-name=aaa-daemon com.aaa.daemon.Main \
 *     --config /data/local/tmp/aaa/config.json --mode f [--port N] [--no-volume-toggle] [--dry-run] [--probe | --probe-keys] [--size WxH] [--pid FILE]
 */
public final class Main {
    private static final SimpleDateFormat CLOCK = new SimpleDateFormat("HH:mm:ss", Locale.US);
    private static volatile long frameStart;

    private Main() {}

    static synchronized void log(String text) {
        System.out.println(CLOCK.format(new Date()) + " " + text);
        System.out.flush();
    }

    public static void main(String[] args) {
        try {
            run(args);
        } catch (Throwable t) {
            log("aaa-daemon: " + t);
            t.printStackTrace();
            System.exit(1);
        }
    }

    private static void run(String[] args) throws Exception {
        String config = "/data/local/tmp/aaa/config.json", mode = "f", pid = null;
        boolean dry = false, probe = false, probeKeys = false, noVolume = false;
        Integer cliPort = null;
        int w = 0, h = 0;
        for (int i = 0; i < args.length; i++) {
            switch (args[i]) {
                case "--config": config = args[++i]; break;
                case "--mode": mode = args[++i]; break;
                case "--pid": pid = args[++i]; break;
                case "--port": cliPort = Integer.valueOf(args[++i]); break;
                case "--dry-run": dry = true; break;
                case "--probe": probe = true; break;
                case "--probe-keys": probeKeys = true; break;
                case "--no-volume-toggle": noVolume = true; break;
                case "--size": {
                    String[] p = args[++i].toLowerCase(Locale.US).split("x");
                    w = Integer.parseInt(p[0]);
                    h = Integer.parseInt(p[1]);
                    break;
                }
                default: throw new IllegalArgumentException("Unknown option " + args[i]);
            }
        }
        if (probeKeys) {
            VolumeKeyListener.probe(8);
            System.exit(0);
        }
        Workarounds.apply();
        if (w <= 0 || h <= 0) {
            int[] s = ScreenCapture.displaySize();
            w = s[0];
            h = s[1];
        }
        log("aaa-daemon: version " + BuildInfo.VERSION);
        log("aaa-daemon: display " + w + "x" + h + ", Android SDK " + Build.VERSION.SDK_INT + (dry ? ", dry run (no taps)" : ""));
        if (pid != null) {
            try (FileWriter out = new FileWriter(pid)) {
                out.write(android.os.Process.myPid() + "\n");
            }
        }
        final int fw = w, fh = h;
        if (probe) {
            final ScreenCapture[] cap = new ScreenCapture[1];
            final long[] first = {0};
            final int[] frames = {0};
            cap[0] = new ScreenCapture(w, h, (frame, arrival) -> {
                if (frames[0]++ == 0) {
                    first[0] = arrival;
                    log(String.format(Locale.US, "probe: first frame %dx%d via %s, centre pixel #%06X", frame.width(), frame.height(), cap[0].method,
                        frame.rgb(fw / 2, fh / 2)));
                }
                double secs = (arrival - first[0]) / 1e9;
                if (secs >= 3) {
                    log(String.format(Locale.US, "probe: %d frames in %.1fs (%.0f fps; a still screen sends few frames)", frames[0], secs, frames[0] / secs));
                    System.exit(0);
                }
            });
            VolumeKeyListener.report();
            cap[0].open();
            log("aaa-daemon: capturing via " + cap[0].method + " (probe)");
            Runtime.getRuntime().addShutdownHook(new Thread(cap[0]::close));
            Looper.loop();
            return;
        }

        StepRunner.Tapper tapper;
        if (dry) {
            tapper = (x, y, hold, delay) -> {
                log(String.format(Locale.US, "dry-run tap %d,%d hold %.0fms delay %.0fms", x, y, hold * 1000, delay * 1000));
                return true;
            };
        } else {
            final TouchInjector touch = new TouchInjector();
            // Delays count from when the frame arrived; time spent looking at it is taken off.
            tapper = (x, y, hold, delay) -> touch.tap(x, y, hold, delay - (System.nanoTime() - frameStart) / 1e9);
        }
        final StepRunner runner = new StepRunner(new File(config), mode, w, h, new BitmapLoader(), tapper, Main::log, new Random());
        final Control control = new Control(mode, runner.app(), () -> runner.zone() == null ? Double.NaN : runner.zone().timing());
        control.listen((state, c) -> log("control: " + state + (c.app() != null ? " (app " + c.app() + ")" : "")));
        control.onStop(() -> {
            Thread t = new Thread(() -> {
                try {
                    Thread.sleep(400); // let the HTTP reply go out
                } catch (InterruptedException ignored) {
                    // exiting anyway
                }
                log("aaa-daemon: stopped from the web page");
                System.exit(0);
            });
            t.start();
        });
        // Self-update: only when updateUrl is in the config. Edits to it apply without a restart.
        final File cfgFile = new File(config).getAbsoluteFile();
        final File dataDir = cfgFile.getParentFile();
        File jarFile = new File(dataDir, "aaa-daemon.jar");
        String cp = System.getenv("CLASSPATH");
        if (cp != null && cp.split(":")[0].endsWith(".jar") && new File(cp.split(":")[0]).isFile()) jarFile = new File(cp.split(":")[0]).getAbsoluteFile();
        final Updater updater = new Updater(control, runner::config, mode, dataDir, jarFile, cfgFile, Updater.launchWords(args), Main::log);
        String updateNote = updater.lastResult();
        if (updateNote != null) log("update: last result: " + updateNote);
        log(updater.configured() ? "update: on, from " + updater.status().get("server") : "update: off (no updateUrl in config.json)");
        int port = cliPort != null ? cliPort : Config.port(runner.config(), null);
        int listening = 0;
        if (port > 0) {
            try {
                ControlServer server = new ControlServer(control, port);
                server.setUpdater(updater);
                listening = server.port();
                log("control: " + server.url() + " (127.0.0.1 only; from the Mac: adb forward tcp:" + server.port() + " tcp:" + server.port() + ")");
            } catch (java.io.IOException e) {
                log("control: web toggle off, could not listen on 127.0.0.1:" + port + " (" + e.getMessage() + ")");
            }
        } else {
            log("control: web toggle off (port 0)");
        }
        if (runner.app() != null) log("app guard: only plays while " + runner.app() + " is in front");

        final ScreenCapture.Consumer consumer = new ScreenCapture.Consumer() {
            @Override public boolean wants(long arrival) {
                return control.active() && runner.wants(arrival / 1e9);
            }

            @Override public void onFrame(BufferFrame frame, long arrival) {
                if (!control.active()) return;
                frameStart = arrival;
                runner.onFrame(frame, arrival / 1e9);
            }
        };
        // The capture exists only while RUNNING. Everything else closes it and sleeps until the state changes.
        final CaptureSupervisor supervisor = new CaptureSupervisor(control, () -> new CaptureSupervisor.Capture() {
            private ScreenCapture cap;

            @Override public void open() throws Exception {
                runner.reset();
                cap = new ScreenCapture(fw, fh, consumer);
                cap.open();
                log("capture: on via " + cap.method);
            }

            @Override public void close() {
                if (cap == null) return;
                cap.close();
                cap = null;
                runner.reset();
                log("capture: off (" + control.state() + ")");
            }
        }, Main::log);
        Runtime.getRuntime().addShutdownHook(new Thread(supervisor::closeNow));
        ForegroundMonitor.start(control, runner::app);
        if (noVolume || !Config.volumeToggle(runner.config())) {
            log("volume-toggle: off (" + (noVolume ? "--no-volume-toggle" : "volumeToggle is false in config.json") + ")");
        } else {
            final com.aaa.daemon.core.VolumeToggle volume = VolumeKeyListener.start(control);
            if (volume != null) Runtime.getRuntime().addShutdownHook(new Thread(volume::close));
        }
        Thread st = new Thread(() -> {
            try {
                supervisor.run();
            } catch (Throwable t) {
                log("aaa-daemon: " + t);
                t.printStackTrace();
                System.exit(1);
            }
        }, "aaa-capture-supervisor");
        st.start();
        log("aaa-daemon: mode " + mode + ", capture follows the control state");
        // The relaunch script waits for this marker. It is written only once /status answers.
        final int statusPort = listening;
        Thread ready = new Thread(() -> {
            try {
                if (statusPort > 0 && !ReadyMarker.awaitStatus(statusPort, 20000)) {
                    log("aaa-daemon: /status did not answer, not reporting ready");
                    return;
                }
                ReadyMarker.write(dataDir, android.os.Process.myPid(), BuildInfo.VERSION);
                log("aaa-daemon: ready (version " + BuildInfo.VERSION + ")");
            } catch (Exception e) {
                log("aaa-daemon: could not write the ready marker: " + e);
            }
        }, "aaa-ready");
        ready.setDaemon(true);
        ready.start();
        Looper.loop();
    }
}
