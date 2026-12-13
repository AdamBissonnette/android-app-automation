package com.aaa.daemon.core;

import java.util.function.Supplier;

/**
 * Polls for the screen state and the foreground app as lazily as it can: the screen is read in process when the
 * phone allows it, dumpsys only when it must, nothing at all for the window when the screen is off or no app is
 * set, and the wait between polls grows when nothing is happening. A user action wakes it at once.
 */
public final class MonitorLoop implements Runnable {
    /** The phone side. Each call may throw; a null or exception from screenOnInProcess switches to the power dump for good. */
    public interface Probes {
        Boolean screenOnInProcess() throws Exception;

        String powerDump() throws Exception;

        String windowDump() throws Exception;

        String activityDump() throws Exception;
    }

    /** Milliseconds to wait before the next poll in a state. */
    public static long pollMs(Control.State s) {
        switch (s) {
            case RUNNING: return 1250;
            case SCREEN_OFF: return 4500;
            case STOPPING: return 0;
            default: return 2500; // PAUSED, WAITING_FOR_APP
        }
    }

    private final Control control;
    private final Supplier<String> app;
    private final Probes probes;
    private final StepRunner.Log log;
    private boolean inProcess = true;
    private int dumps;

    public MonitorLoop(Control control, Supplier<String> app, Probes probes, StepRunner.Log log) {
        this.control = control;
        this.app = app;
        this.probes = probes;
        this.log = log;
    }

    /** dumpsys processes asked for so far. */
    public int dumps() { return dumps; }

    public boolean inProcess() { return inProcess; }

    /** One poll. Returns {version to sleep on, milliseconds to sleep}. */
    public long[] cycle() throws Exception {
        String pkg = app.get();
        control.setApp(pkg);
        long v0 = control.version();
        Boolean screen = null;
        if (inProcess) {
            try {
                screen = probes.screenOnInProcess();
            } catch (Exception e) {
                log.line("monitor: in-process screen check failed (" + e + "), using dumpsys");
            }
            if (screen == null) inProcess = false;
        }
        if (screen == null) {
            dumps++;
            screen = ForegroundParser.screenOn(probes.powerDump());
        }
        String fg = null;
        if (pkg != null && screen != Boolean.FALSE) {
            dumps++;
            String window = probes.windowDump();
            fg = ForegroundParser.foregroundPackage(window);
            if (fg == null) {
                dumps++;
                fg = ForegroundParser.foregroundPackage(window + "\n" + probes.activityDump());
            }
        }
        boolean changed = control.observe(fg, screen);
        // Our own change of state moved the version once; a click in between moved it again, and wakes us.
        return new long[] {v0 + (changed ? 1 : 0), pollMs(control.state())};
    }

    @Override public void run() {
        while (!Thread.currentThread().isInterrupted()) {
            long[] next;
            try {
                next = cycle();
            } catch (Exception e) {
                log.line("monitor: " + e);
                next = new long[] {control.version(), pollMs(control.state())};
            }
            if (control.state() == Control.State.STOPPING) return;
            control.awaitVersion(next[0], next[1]);
        }
    }
}
