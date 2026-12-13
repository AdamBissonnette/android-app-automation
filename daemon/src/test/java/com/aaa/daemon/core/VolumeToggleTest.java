package com.aaa.daemon.core;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import org.junit.After;
import org.junit.Test;

public class VolumeToggleTest {
    /** A getevent that prints what the test feeds it, until the test finishes it. */
    static final class Fake extends java.lang.Process {
        final PipedOutputStream feed = new PipedOutputStream();
        final PipedInputStream in;
        volatile int exit = -1;
        final AtomicBoolean destroyed = new AtomicBoolean();

        Fake() throws IOException { in = new PipedInputStream(feed, 1 << 16); }

        Fake say(String text) throws IOException {
            feed.write(text.getBytes(StandardCharsets.UTF_8));
            feed.flush();
            return this;
        }

        Fake finish(int code) throws IOException {
            exit = code;
            feed.close();
            return this;
        }

        @Override public OutputStream getOutputStream() { return OutputStream.nullOutputStream(); }

        @Override public InputStream getInputStream() { return in; }

        @Override public InputStream getErrorStream() { return InputStream.nullInputStream(); }

        @Override public int waitFor() { return exit; }

        @Override public int exitValue() { return exit; }

        @Override public void destroy() {
            destroyed.set(true);
            try {
                feed.close();
            } catch (IOException ignored) {
                // closed
            }
        }
    }

    private static final String LP = "add device 1: /dev/input/event1\n  name:     \"gpio-keys\"\n  events:\n    KEY (0001): KEY_VOLUMEDOWN KEY_VOLUMEUP KEY_POWER\n";
    private static final String DOWN = "/dev/input/event1: EV_KEY       KEY_VOLUMEDOWN       DOWN\n";
    private static final String UP = "/dev/input/event1: EV_KEY       KEY_VOLUMEDOWN       UP\n";

    private final List<String> log = Collections.synchronizedList(new ArrayList<>());
    private final List<List<String>> spawned = Collections.synchronizedList(new ArrayList<>());
    private final List<Fake> live = Collections.synchronizedList(new ArrayList<>());
    private final ConcurrentLinkedQueue<Long> clock = new ConcurrentLinkedQueue<>();
    private final Control control = new Control("f", null, null);
    private VolumeToggle vt;

    @After public void after() {
        if (vt != null) vt.close();
    }

    private VolumeToggle make(VolumeToggle.Spawner s) {
        vt = new VolumeToggle(control, s, log::add, () -> clock.isEmpty() ? 0 : clock.poll());
        vt.startupMs = 150;
        vt.restartMs = 20;
        return vt;
    }

    private static void until(String what, BooleanSupplier c) throws Exception {
        long end = System.currentTimeMillis() + 3000;
        while (!c.getAsBoolean()) {
            if (System.currentTimeMillis() > end) fail("timed out: " + what);
            Thread.sleep(5);
        }
    }

    private boolean logged(String part) {
        synchronized (log) {
            for (String l : log) if (l.contains(part)) return true;
        }
        return false;
    }

    /** getevent -lp answers at once with lp; getevent -l ... stays open for the test to feed. */
    private VolumeToggle.Spawner normal(String lp) {
        return cmd -> {
            spawned.add(Arrays.asList(cmd));
            Fake f = new Fake();
            if (cmd.length > 1 && cmd[1].equals("-lp")) return f.say(lp).finish(0);
            live.add(f);
            return f;
        };
    }

    @Test public void threeDownsPauseThenThreeResume() throws Exception {
        make(normal(LP)).start();
        until("listening", () -> logged("listening via getevent (3x Vol Down)"));
        assertEquals(Arrays.asList("getevent", "-l", "/dev/input/event1"), spawned.get(1));
        assertTrue(log.toString(), logged("/dev/input/event1 [gpio-keys]"));
        Fake f = live.get(0);
        clock.addAll(Arrays.asList(1000L, 1300L, 1600L));
        for (int i = 0; i < 3; i++) f.say(DOWN).say(UP);
        until("paused", () -> control.manualPaused());
        assertTrue(log.toString(), logged("volume-toggle: 3x Vol Down -> PAUSED"));
        clock.addAll(Arrays.asList(9000L, 9300L, 9600L));
        for (int i = 0; i < 3; i++) f.say(DOWN).say(UP);
        until("resumed", () -> !control.manualPaused());
        assertTrue(log.toString(), logged("volume-toggle: 3x Vol Down -> RUNNING"));
    }

    @Test public void releasesRepeatsVolumeUpAndTouchAreIgnored() throws Exception {
        make(normal(LP)).start();
        until("listening", () -> logged("listening via"));
        Fake f = live.get(0);
        clock.addAll(Arrays.asList(1000L, 1100L, 1200L, 1300L));
        for (int i = 0; i < 6; i++) f.say(UP);
        for (int i = 0; i < 6; i++) f.say("/dev/input/event1: EV_KEY       KEY_VOLUMEDOWN       REPEAT\n");
        for (int i = 0; i < 6; i++) f.say("/dev/input/event1: EV_KEY       KEY_VOLUMEUP         DOWN\n");
        f.say("/dev/input/event3: EV_ABS       ABS_MT_POSITION_X    000001a4\n/dev/input/event3: EV_KEY       BTN_TOUCH            DOWN\n");
        f.say(DOWN).say(DOWN);
        Thread.sleep(300);
        assertFalse("two Volume Down presses is not enough", control.manualPaused());
        assertEquals("only the two presses consumed the clock", 2, 4 - clock.size());
    }

    @Test public void noVolumeDeviceFallsBackToAllDevices() throws Exception {
        make(normal("add device 1: /dev/input/event3\n  name: \"touch\"\n  KEY (0001): BTN_TOUCH\n")).start();
        until("listening", () -> logged("listening via getevent (3x Vol Down) on all input devices"));
        assertTrue(log.toString(), logged("found no Volume Down device"));
        assertTrue(logged("falling back to getevent -l on all devices"));
        assertEquals(Arrays.asList("getevent", "-l"), spawned.get(1));
        clock.addAll(Arrays.asList(1000L, 1300L, 1600L));
        Fake f = live.get(0);
        f.say(DOWN).say(DOWN).say(DOWN);
        until("paused", () -> control.manualPaused());
    }

    @Test public void permissionDeniedEverywhereDisablesCleanly() throws Exception {
        String denied = "could not get driver version for /dev/input/event0, Permission denied\n";
        make(cmd -> {
            spawned.add(Arrays.asList(cmd));
            return new Fake().say(denied).finish(1);
        }).start();
        until("disabled", () -> vt.status().startsWith("disabled"));
        assertTrue(log.toString(), logged("volume-toggle: getevent -lp found no Volume Down device (could not get driver version for /dev/input/event0, Permission denied)"));
        assertTrue(log.toString(), logged("volume-toggle: getevent unavailable (could not get driver version for /dev/input/event0, Permission denied), volume toggle disabled"));
        assertFalse(control.manualPaused());
    }

    @Test public void deniedPerDeviceFallsBackThenDisables() throws Exception {
        make(cmd -> {
            spawned.add(Arrays.asList(cmd));
            Fake f = new Fake();
            if (cmd[1].equals("-lp")) return f.say(LP).finish(0);
            return f.say("could not open /dev/input/event1, Permission denied\n").finish(1);
        }).start();
        until("disabled", () -> vt.status().startsWith("disabled"));
        assertTrue(log.toString(), logged("getevent unavailable (could not open /dev/input/event1, Permission denied), falling back to getevent -l on all devices"));
        assertEquals("tried the device, then everything", 3, spawned.size());
        assertTrue(logged("volume toggle disabled"));
    }

    @Test public void cannotRunGeteventAtAll() throws Exception {
        make(cmd -> { throw new IOException("Cannot run program \"getevent\": error=2, No such file or directory"); }).start();
        until("disabled", () -> vt.status().startsWith("disabled"));
        assertTrue(log.toString(), logged("volume-toggle: getevent unavailable"));
    }

    @Test public void closeStopsTheGetevent() throws Exception {
        make(normal(LP)).start();
        until("listening", () -> logged("listening via"));
        vt.close();
        until("destroyed", () -> live.get(0).destroyed.get());
    }

    @Test public void geteventEndingLaterIsRestarted() throws Exception {
        make(normal(LP)).start();
        until("listening", () -> logged("listening via"));
        live.get(0).finish(0);
        until("restart", () -> logged("the input reader ended, restarting"));
        until("second getevent", () -> live.size() == 2);
        clock.addAll(Arrays.asList(1000L, 1300L, 1600L));
        live.get(1).say(DOWN).say(DOWN).say(DOWN);
        until("paused", () -> control.manualPaused());
    }

    @Test public void discoverReportsDevicesAndProblems() throws Exception {
        VolumeToggle.Discovery d = VolumeToggle.discover(cmd -> new Fake().say(LP).finish(0));
        assertEquals("gpio-keys", d.devices.get("/dev/input/event1"));
        assertNull(d.problem);
        d = VolumeToggle.discover(cmd -> new Fake().finish(1));
        assertTrue(d.devices.isEmpty());
        assertEquals("getevent -lp printed nothing", d.problem);
    }
}
