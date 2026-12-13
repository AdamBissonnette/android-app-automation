package com.aaa.daemon.core;

/**
 * Keeps the screen capture open only while Control says RUNNING. Any other state closes it completely, so the
 * compositor stops feeding a mirror nobody reads, and the thread sleeps on Control until the state changes.
 * It reopens by itself when the state returns to RUNNING.
 */
public final class CaptureSupervisor {
    public interface Capture {
        void open() throws Exception;

        void close();
    }

    public interface Factory {
        Capture create();
    }

    /** Failed reopens in a row, after the first successful open, before it gives up. */
    static final int MAX_REOPEN_FAILURES = 5;

    private final Control control;
    private final Factory factory;
    private final StepRunner.Log log;
    private Capture capture;
    private boolean everOpened;
    private int failures;
    private volatile boolean shutdown;
    long retryMs = 2000;
    private int opens, closes;

    public CaptureSupervisor(Control control, Factory factory, StepRunner.Log log) {
        this.control = control;
        this.factory = factory;
        this.log = log;
    }

    public synchronized int opens() { return opens; }

    public synchronized int closes() { return closes; }

    public synchronized boolean isOpen() { return capture != null; }

    /** Runs until the state is STOPPING, then closes. A first open that fails, or too many reopens that fail, throw. */
    public void run() throws Exception {
        while (!shutdown) {
            Control.State s = control.state();
            if (s == Control.State.STOPPING) {
                close();
                return;
            }
            if (s == Control.State.RUNNING) {
                if (!isOpen()) {
                    try {
                        openNow();
                        failures = 0;
                    } catch (Exception e) {
                        if (!everOpened || ++failures > MAX_REOPEN_FAILURES) throw e;
                        log.line("capture: reopen failed (" + e + "), retrying");
                        control.awaitState(s, retryMs);
                        continue;
                    }
                }
            } else if (isOpen()) {
                close();
            }
            control.awaitState(s, 0);
        }
    }

    private synchronized void openNow() throws Exception {
        Capture c = factory.create();
        try {
            c.open();
        } catch (Exception e) {
            try {
                c.close();
            } catch (RuntimeException ignored) {
                // it never opened
            }
            throw e;
        }
        capture = c;
        everOpened = true;
        opens++;
    }

    /** Closes the capture and ends run(). Safe from any thread, and from a shutdown hook. */
    public void closeNow() {
        shutdown = true;
        close();
    }

    private synchronized void close() {
        if (capture != null) {
            Capture c = capture;
            capture = null;
            closes++;
            c.close();
        }
    }
}
