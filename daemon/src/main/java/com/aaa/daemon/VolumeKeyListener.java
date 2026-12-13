package com.aaa.daemon;

import com.aaa.daemon.core.Control;
import com.aaa.daemon.core.GeteventParser;
import com.aaa.daemon.core.VolumeToggle;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

/** Phone side of VolumeToggle: spawns getevent. Never throws into the daemon. */
final class VolumeKeyListener {
    private VolumeKeyListener() {}

    private static final VolumeToggle.Spawner SPAWN = cmd -> new ProcessBuilder(cmd).redirectErrorStream(true).start();

    private static long nowMs() { return System.nanoTime() / 1_000_000L; }

    /** Starts listening in the background. The returned object closes the getevent processes. */
    static VolumeToggle start(Control control) {
        try {
            VolumeToggle vt = new VolumeToggle(control, SPAWN, Main::log, VolumeKeyListener::nowMs);
            vt.start();
            return vt;
        } catch (Throwable t) {
            Main.log("volume-toggle: could not start (" + t + ")");
            return null;
        }
    }

    /** For --probe: can getevent see a Volume Down key? Returns at once. */
    static void report() {
        try {
            VolumeToggle.Discovery d = VolumeToggle.discover(SPAWN);
            if (d.devices.isEmpty()) {
                Main.log("probe: volume-toggle would fall back to getevent -l on all devices (" + d.problem + "). Try --probe-keys");
            } else {
                StringBuilder s = new StringBuilder();
                for (Map.Entry<String, String> e : d.devices.entrySet()) s.append(s.length() > 0 ? ", " : "").append(e.getKey()).append(" [").append(e.getValue()).append("]");
                Main.log("probe: volume-toggle can listen on " + s);
            }
        } catch (Throwable t) {
            Main.log("probe: volume-toggle check failed (" + t + ")");
        }
    }

    /** For --probe-keys: listens for the given seconds and says what it saw. Press Volume Down 3 times to see it fire. */
    static void probe(int seconds) {
        Control c = new Control("probe", null, null);
        AtomicInteger downs = new AtomicInteger();
        VolumeToggle vt = new VolumeToggle(c, SPAWN, Main::log, VolumeKeyListener::nowMs);
        vt.keySink = k -> {
            Main.log("probe-keys: " + k);
            if (k.isVolumeDown() && k.action == GeteventParser.Action.DOWN) downs.incrementAndGet();
        };
        vt.start();
        Main.log("probe-keys: press Volume Down (3 times quickly to see the toggle fire) for " + seconds + " s...");
        try {
            Thread.sleep(seconds * 1000L);
        } catch (InterruptedException ignored) {
            // ending anyway
        }
        Main.log("probe-keys: " + vt.status() + "; " + downs.get() + " Volume Down press(es) seen; toggle fired " + (c.manualPaused() ? "an odd number of times (now PAUSED)" : "an even number of times (or never)"));
        vt.close();
    }
}
