package com.aaa.daemon.core;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.function.DoubleSupplier;

/**
 * Whether the daemon should be playing right now. Precedence: stopping, then a manual pause (web toggle),
 * then screen off, then waiting for the target app, else running. Threads can sleep until it changes.
 */
public final class Control {
    public enum State { RUNNING, PAUSED, WAITING_FOR_APP, SCREEN_OFF, STOPPING }

    public interface Listener {
        void onState(State state, Control control);
    }

    private final String mode;
    private final DoubleSupplier timing;
    private final long started = System.nanoTime();
    private volatile boolean manualPaused, stopping, screenOn = true, foregroundOk = true;
    private volatile String app, foreground;
    private volatile Runnable onStop = () -> {};
    private volatile Listener listener;
    private State last = State.RUNNING;
    private long version;

    public Control(String mode, String app, DoubleSupplier timing) {
        this.mode = mode;
        this.timing = timing;
        setApp(app);
    }

    public void onStop(Runnable r) { onStop = r; }

    public void listen(Listener l) { listener = l; }

    /** The package to keep in front, or null for none. A new package is not trusted until the monitor has seen it. */
    public synchronized void setApp(String pkg) {
        if (pkg != null && pkg.trim().isEmpty()) pkg = null;
        if (Objects.equals(pkg, app)) return;
        app = pkg;
        foregroundOk = pkg == null;
        poke();
        changed();
    }

    /** What the monitor saw. null for a part it could not read keeps the last answer. True when the state changed. */
    public synchronized boolean observe(String foregroundPackage, Boolean screenIsOn) {
        if (screenIsOn != null) screenOn = screenIsOn;
        if (foregroundPackage != null) {
            foreground = foregroundPackage;
            foregroundOk = app == null || app.equals(foregroundPackage);
        }
        return changed();
    }

    public synchronized State pause() { manualPaused = true; poke(); changed(); return state(); }

    public synchronized State resume() { manualPaused = false; poke(); changed(); return state(); }

    public synchronized State toggle() { manualPaused = !manualPaused; poke(); changed(); return state(); }

    public synchronized State stop() {
        if (!stopping) {
            stopping = true;
            poke();
            changed();
            onStop.run();
        }
        return state();
    }

    public State state() {
        if (stopping) return State.STOPPING;
        if (manualPaused) return State.PAUSED;
        if (!screenOn) return State.SCREEN_OFF;
        if (app != null && !foregroundOk) return State.WAITING_FOR_APP;
        return State.RUNNING;
    }

    /** True when frames should be played and taps sent. */
    public boolean active() { return state() == State.RUNNING; }

    public boolean manualPaused() { return manualPaused; }

    public String app() { return app; }

    /** Counts every change of state and every user action (pause, resume, toggle, stop, a new app). */
    public synchronized long version() { return version; }

    /** Sleeps until the version is no longer seen, or ms passes (0 waits as long as it takes). Returns the version. */
    public synchronized long awaitVersion(long seen, long ms) {
        long end = ms > 0 ? System.nanoTime() + ms * 1_000_000L : 0;
        try {
            while (version == seen) {
                if (ms > 0) {
                    long left = (end - System.nanoTime()) / 1_000_000L;
                    if (left <= 0) break;
                    wait(left);
                } else {
                    wait();
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        return version;
    }

    /** Sleeps until the state is no longer seen, or ms passes (0 waits as long as it takes). Returns the state. */
    public synchronized State awaitState(State seen, long ms) {
        long end = ms > 0 ? System.nanoTime() + ms * 1_000_000L : 0;
        try {
            while (state() == seen) {
                if (ms > 0) {
                    long left = (end - System.nanoTime()) / 1_000_000L;
                    if (left <= 0) break;
                    wait(left);
                } else {
                    wait();
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        return state();
    }

    private void poke() {
        version++;
        notifyAll();
    }

    private boolean changed() {
        State now = state();
        if (now == last) return false;
        last = now;
        poke();
        Listener l = listener;
        if (l != null) l.onState(now, this);
        return true;
    }

    public Map<String, Object> status(String url) {
        Map<String, Object> m = new LinkedHashMap<>();
        State s = state();
        m.put("state", s.name());
        m.put("running", s == State.RUNNING);
        m.put("manualPaused", manualPaused);
        m.put("version", BuildInfo.VERSION);
        m.put("mode", mode);
        m.put("app", app);
        m.put("foreground", foreground);
        m.put("screenOn", screenOn);
        double t = timing == null ? Double.NaN : timing.getAsDouble();
        m.put("timing", Double.isNaN(t) ? null : (Object) Double.valueOf(Math.round(t * 10000.0) / 10000.0));
        m.put("uptimeSeconds", (double) ((System.nanoTime() - started) / 1_000_000_000L));
        m.put("url", url);
        return m;
    }
}
