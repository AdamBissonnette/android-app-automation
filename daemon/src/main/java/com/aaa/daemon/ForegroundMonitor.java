package com.aaa.daemon;

import android.os.IBinder;
import com.aaa.daemon.core.Control;
import com.aaa.daemon.core.MonitorLoop;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.lang.reflect.Method;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/**
 * The phone side of MonitorLoop. The screen state comes from IPowerManager.isInteractive() in this process when
 * that works (no subprocess at all); otherwise, and for the foreground app, from grep-filtered dumpsys.
 */
final class ForegroundMonitor implements MonitorLoop.Probes {
    private Object power;
    private Method isInteractive;

    private ForegroundMonitor() {
        try {
            Class<?> sm = Class.forName("android.os.ServiceManager");
            IBinder binder = (IBinder) sm.getMethod("getService", String.class).invoke(null, "power");
            if (binder == null) throw new IllegalStateException("no power service");
            Class<?> stub = Class.forName("android.os.IPowerManager$Stub");
            power = stub.getMethod("asInterface", IBinder.class).invoke(null, binder);
            isInteractive = Class.forName("android.os.IPowerManager").getMethod("isInteractive");
        } catch (Throwable t) {
            Main.log("monitor: in-process screen check unavailable (" + t + "), using dumpsys power");
            power = null;
        }
    }

    static void start(Control control, Supplier<String> app) {
        MonitorLoop loop = new MonitorLoop(control, app, new ForegroundMonitor(), Main::log);
        Thread t = new Thread(loop, "aaa-foreground");
        t.setDaemon(true);
        t.start();
    }

    @Override public Boolean screenOnInProcess() throws Exception {
        if (power == null) return null;
        return (Boolean) isInteractive.invoke(power);
    }

    @Override public String powerDump() throws Exception {
        return sh("dumpsys power | grep -E 'mWakefulness=|Display Power'");
    }

    @Override public String windowDump() throws Exception {
        return sh("dumpsys window | grep -E 'mCurrentFocus|mFocusedApp'");
    }

    @Override public String activityDump() throws Exception {
        return sh("dumpsys activity activities | grep -E 'ResumedActivity'");
    }

    private static String sh(String command) throws Exception {
        java.lang.Process p = new ProcessBuilder("sh", "-c", command).redirectErrorStream(true).start();
        try {
            InputStream in = p.getInputStream();
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            if (!p.waitFor(3, TimeUnit.SECONDS)) p.destroyForcibly();
            return out.toString("UTF-8");
        } finally {
            p.destroy();
        }
    }
}
