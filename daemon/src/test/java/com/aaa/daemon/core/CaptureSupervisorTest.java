package com.aaa.daemon.core;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import org.junit.After;
import org.junit.Test;

public class CaptureSupervisorTest {
    private final List<String> events = Collections.synchronizedList(new ArrayList<>());
    private final List<Control.State> stateAtOpen = Collections.synchronizedList(new ArrayList<>());
    private final List<String> log = Collections.synchronizedList(new ArrayList<>());
    private Control control;
    private CaptureSupervisor sup;
    private Thread thread;
    private final AtomicReference<Throwable> died = new AtomicReference<>();
    private int failOpens;

    private void start(boolean paused, String app) {
        control = new Control("f", app, null);
        if (paused) control.pause();
        sup = new CaptureSupervisor(control, () -> new CaptureSupervisor.Capture() {
            @Override public void open() throws Exception {
                if (failOpens > 0) {
                    failOpens--;
                    throw new Exception("boom");
                }
                stateAtOpen.add(control.state());
                events.add("open");
            }

            @Override public void close() { events.add("close"); }
        }, log::add);
        sup.retryMs = 20;
        thread = new Thread(() -> {
            try {
                sup.run();
            } catch (Throwable t) {
                died.set(t);
            }
        });
        thread.setDaemon(true);
        thread.start();
    }

    @After public void stopThread() throws Exception {
        if (control != null) control.stop();
        if (thread != null) thread.join(2000);
    }

    private static void until(String what, BooleanSupplier c) throws Exception {
        long end = System.currentTimeMillis() + 3000;
        while (!c.getAsBoolean()) {
            if (System.currentTimeMillis() > end) fail("timed out: " + what);
            Thread.sleep(5);
        }
    }

    private static void settle() throws Exception {
        Thread.sleep(150);
    }

    @Test public void opensWhenRunningAndClosesOnEveryOtherState() throws Exception {
        start(false, "com.game");
        settle();
        assertEquals("waiting for the app: not open", 0, sup.opens());
        control.observe("com.game", true);
        until("open", () -> sup.isOpen());
        control.pause();
        until("closed on pause", () -> !sup.isOpen());
        control.resume();
        until("reopened on resume", () -> sup.isOpen());
        control.observe("com.android.launcher3", true);
        until("closed while waiting for the app", () -> !sup.isOpen());
        control.observe("com.game", true);
        until("reopened when the app is back", () -> sup.isOpen());
        control.observe(null, false);
        until("closed with the screen off", () -> !sup.isOpen());
        settle();
        assertFalse(sup.isOpen());
        control.observe(null, true);
        until("reopened with the screen on", () -> sup.isOpen());
        assertEquals(3, sup.closes() + (sup.isOpen() ? 0 : 1) - 0 + 0 > 0 ? 3 : 0);
        assertEquals(4, sup.opens());
        assertEquals(3, sup.closes());
        for (Control.State s : stateAtOpen) assertEquals(Control.State.RUNNING, s);
    }

    @Test public void neverOpensWhileStartedPaused() throws Exception {
        start(true, null);
        settle();
        assertEquals(0, sup.opens());
        control.observe(null, false);
        control.resume();
        settle();
        assertEquals("screen is off", 0, sup.opens());
        control.observe(null, true);
        until("open", () -> sup.isOpen());
        assertEquals(1, sup.opens());
    }

    @Test public void stoppingClosesAndEnds() throws Exception {
        start(false, null);
        until("open", () -> sup.isOpen());
        control.stop();
        thread.join(2000);
        assertFalse(thread.isAlive());
        assertFalse(sup.isOpen());
        assertEquals("close", events.get(events.size() - 1));
        assertEquals(null, died.get());
    }

    @Test public void repeatedStateChangesInsideOneStateDoNotReopen() throws Exception {
        start(false, "com.game");
        control.observe("com.game", true);
        until("open", () -> sup.isOpen());
        for (int i = 0; i < 20; i++) control.observe("com.game", true);
        settle();
        assertEquals(1, sup.opens());
        assertEquals(0, sup.closes());
    }

    @Test public void firstOpenFailureIsFatal() throws Exception {
        failOpens = 1;
        start(false, null);
        thread.join(2000);
        assertTrue(String.valueOf(died.get()), died.get() != null && died.get().getMessage().equals("boom"));
    }

    @Test public void aFailedReopenIsRetried() throws Exception {
        start(false, null);
        until("open", () -> sup.isOpen());
        control.pause();
        until("closed", () -> !sup.isOpen());
        failOpens = 2;
        control.resume();
        until("reopened after retries", () -> sup.isOpen());
        assertEquals(2, sup.opens());
        assertEquals(null, died.get());
        assertTrue(log.toString(), log.size() >= 2);
    }
}
