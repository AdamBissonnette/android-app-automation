package com.aaa.daemon.core;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import java.util.concurrent.atomic.AtomicInteger;
import org.junit.Test;

public class MonitorLoopTest {
    static final String WINDOW_GAME = "mCurrentFocus=Window{1a u0 com.game/com.game.Main}\n";

    static final class Fake implements MonitorLoop.Probes {
        Boolean inProcess = Boolean.TRUE;
        boolean inProcessThrows;
        String power = "mWakefulness=Awake\nDisplay Power: state=ON\n";
        String window = WINDOW_GAME, activity = "";
        final AtomicInteger inProcessCalls = new AtomicInteger(), powerCalls = new AtomicInteger(), windowCalls = new AtomicInteger(),
            activityCalls = new AtomicInteger();

        @Override public Boolean screenOnInProcess() throws Exception {
            inProcessCalls.incrementAndGet();
            if (inProcessThrows) throw new IllegalStateException("no binder");
            return inProcess;
        }

        @Override public String powerDump() { powerCalls.incrementAndGet(); return power; }

        @Override public String windowDump() { windowCalls.incrementAndGet(); return window; }

        @Override public String activityDump() { activityCalls.incrementAndGet(); return activity; }
    }

    private static MonitorLoop loop(Control c, Fake f, String app) {
        return new MonitorLoop(c, () -> app, f, s -> {});
    }

    @Test public void backoffByState() {
        assertTrue(MonitorLoop.pollMs(Control.State.RUNNING) >= 1000 && MonitorLoop.pollMs(Control.State.RUNNING) <= 1500);
        assertEquals(2500, MonitorLoop.pollMs(Control.State.PAUSED));
        assertEquals(2500, MonitorLoop.pollMs(Control.State.WAITING_FOR_APP));
        assertTrue(MonitorLoop.pollMs(Control.State.SCREEN_OFF) >= 4000 && MonitorLoop.pollMs(Control.State.SCREEN_OFF) <= 5000);
    }

    @Test public void cycleReturnsTheWaitForTheNewState() throws Exception {
        Control c = new Control("f", "com.game", null);
        Fake f = new Fake();
        MonitorLoop m = loop(c, f, "com.game");
        assertEquals(MonitorLoop.pollMs(Control.State.RUNNING), m.cycle()[1]);
        f.inProcess = false;
        assertEquals(MonitorLoop.pollMs(Control.State.SCREEN_OFF), m.cycle()[1]);
        f.inProcess = true;
        f.window = "mCurrentFocus=Window{1a u0 com.android.launcher3/x.Y}\n";
        assertEquals(MonitorLoop.pollMs(Control.State.WAITING_FOR_APP), m.cycle()[1]);
        c.pause();
        assertEquals(MonitorLoop.pollMs(Control.State.PAUSED), m.cycle()[1]);
    }

    @Test public void noAppAndInProcessScreenMeansNoDumpsys() throws Exception {
        Control c = new Control("f", null, null);
        Fake f = new Fake();
        MonitorLoop m = loop(c, f, null);
        for (int i = 0; i < 5; i++) m.cycle();
        assertEquals(0, m.dumps());
        assertEquals(0, f.powerCalls.get() + f.windowCalls.get() + f.activityCalls.get());
        assertEquals(5, f.inProcessCalls.get());
        f.inProcess = false;
        m.cycle();
        assertEquals(Control.State.SCREEN_OFF, c.state());
        assertEquals(0, m.dumps());
    }

    @Test public void screenOffSkipsTheWindowAndActivityDumps() throws Exception {
        Control c = new Control("f", "com.game", null);
        Fake f = new Fake();
        f.inProcess = false;
        MonitorLoop m = loop(c, f, "com.game");
        for (int i = 0; i < 4; i++) m.cycle();
        assertEquals(0, f.windowCalls.get());
        assertEquals(0, f.activityCalls.get());
        assertEquals(0, f.powerCalls.get());
    }

    @Test public void screenOnWithAppReadsTheWindowOnly() throws Exception {
        Control c = new Control("f", "com.game", null);
        Fake f = new Fake();
        MonitorLoop m = loop(c, f, "com.game");
        m.cycle();
        assertEquals(1, f.windowCalls.get());
        assertEquals(0, f.activityCalls.get());
        assertEquals(Control.State.RUNNING, c.state());
        f.window = "mCurrentFocus=null\n";
        f.activity = "  topResumedActivity=ActivityRecord{1 u0 com.other/.A t1}\n";
        m.cycle();
        assertEquals("the activity dump only when the window one does not say", 1, f.activityCalls.get());
        assertEquals(Control.State.WAITING_FOR_APP, c.state());
    }

    @Test public void fallsBackToDumpsysPowerForGood() throws Exception {
        Control c = new Control("f", null, null);
        Fake f = new Fake();
        f.inProcessThrows = true;
        MonitorLoop m = loop(c, f, null);
        m.cycle();
        assertFalse(m.inProcess());
        assertEquals(1, f.powerCalls.get());
        f.power = "mWakefulness=Asleep\nDisplay Power: state=OFF\n";
        m.cycle();
        assertEquals("not asked again", 1, f.inProcessCalls.get());
        assertEquals(Control.State.SCREEN_OFF, c.state());

        Fake g = new Fake();
        g.inProcess = null; // unsupported
        MonitorLoop n = loop(new Control("f", null, null), g, null);
        n.cycle();
        n.cycle();
        assertEquals(1, g.inProcessCalls.get());
        assertEquals(2, g.powerCalls.get());
    }

    @Test public void aUserClickWakesTheSleepingMonitorAtOnce() throws Exception {
        Control c = new Control("f", "com.game", null);
        Fake f = new Fake();
        c.pause(); // PAUSED polls every 2.5 s
        MonitorLoop m = loop(c, f, "com.game");
        Thread t = new Thread(m, "monitor");
        t.setDaemon(true);
        t.start();
        long end = System.currentTimeMillis() + 2000;
        while (f.inProcessCalls.get() < 1 && System.currentTimeMillis() < end) Thread.sleep(5);
        assertEquals(1, f.inProcessCalls.get());
        Thread.sleep(300);
        assertEquals("asleep, nothing polled", 1, f.inProcessCalls.get());
        long t0 = System.nanoTime();
        c.resume();
        while (f.inProcessCalls.get() < 2 && System.currentTimeMillis() < end + 3000) Thread.sleep(2);
        long ms = (System.nanoTime() - t0) / 1_000_000;
        assertEquals(2, f.inProcessCalls.get());
        assertTrue("woke in " + ms + " ms, not 2500", ms < 400);
        System.out.println("monitor wake after Resume: " + ms + " ms");
        c.toggle();
        end = System.currentTimeMillis() + 2000;
        while (f.inProcessCalls.get() < 3 && System.currentTimeMillis() < end) Thread.sleep(2);
        assertEquals("toggle wakes it too", 3, f.inProcessCalls.get());
        c.stop();
        t.join(2000);
        assertFalse(t.isAlive());
        assertNotNull(m);
    }

    @Test public void itsOwnStateChangeDoesNotSpinIt() throws Exception {
        Control c = new Control("f", "com.game", null);
        Fake f = new Fake();
        f.window = "mCurrentFocus=Window{1a u0 com.other/x.Y}\n"; // WAITING_FOR_APP after the first poll
        MonitorLoop m = loop(c, f, "com.game");
        Thread t = new Thread(m);
        t.setDaemon(true);
        t.start();
        Thread.sleep(500);
        assertEquals(1, f.inProcessCalls.get());
        c.stop();
        t.join(2000);
    }
}
