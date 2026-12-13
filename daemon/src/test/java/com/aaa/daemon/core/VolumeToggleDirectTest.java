package com.aaa.daemon.core;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.IOException;
import java.io.InputStream;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import org.junit.After;
import org.junit.Test;

public class VolumeToggleDirectTest {
    static final class Pipe {
        final PipedOutputStream out = new PipedOutputStream();
        final PipedInputStream in;
        final AtomicBoolean closed = new AtomicBoolean();
        Pipe() throws IOException {
            in = new PipedInputStream(out, 1 << 16) {
                @Override public void close() throws IOException { closed.set(true); super.close(); }
            };
        }
        void send(byte[] b) throws IOException { out.write(b); out.flush(); }
    }

    private static final String LP = "add device 1: /dev/input/event0\n  name:     \"gpio_keys\"\n  events:\n    KEY (0001): KEY_VOLUMEDOWN        KEY_VOLUMEUP          KEY_POWER\n";
    private final List<String> log = Collections.synchronizedList(new ArrayList<>());
    private final List<List<String>> spawned = Collections.synchronizedList(new ArrayList<>());
    private final Map<String, Pipe> pipes = new ConcurrentHashMap<>();
    private final ConcurrentLinkedQueue<Long> clock = new ConcurrentLinkedQueue<>();
    private final Control control = new Control("f", null, null);
    private VolumeToggle vt;

    @After public void after() { if (vt != null) vt.close(); }

    private boolean logged(String part) {
        synchronized (log) { for (String l : log) if (l.contains(part)) return true; }
        return false;
    }

    private static void until(String what, BooleanSupplier c) throws Exception {
        long end = System.currentTimeMillis() + 3000;
        while (!c.getAsBoolean()) {
            if (System.currentTimeMillis() > end) fail("timed out: " + what);
            Thread.sleep(5);
        }
    }

    private VolumeToggle.Spawner lpOnly() {
        return cmd -> {
            spawned.add(Arrays.asList(cmd));
            VolumeToggleTest.Fake f = new VolumeToggleTest.Fake();
            if (cmd.length > 1 && cmd[1].equals("-lp")) return f.say(LP).finish(0);
            return f.finish(1); // a getevent -l that dies at once: must not be needed
        };
    }

    private VolumeToggle make(boolean bits64, VolumeToggle.DeviceOpener opener) {
        vt = new VolumeToggle(control, lpOnly(), opener, bits64, log::add, () -> clock.isEmpty() ? 0 : clock.poll());
        vt.startupMs = 150;
        vt.restartMs = 20;
        return vt;
    }

    private VolumeToggle.DeviceOpener pipeOpener() {
        return path -> {
            Pipe p = new Pipe();
            pipes.put(path, p);
            return p.in;
        };
    }

    private void press(Pipe p, boolean bits64, int code, int value) throws IOException {
        p.send(InputEventParserTest.rec(bits64, 1, code, value));
        p.send(InputEventParserTest.rec(bits64, 0, 0, 0));
    }

    @Test public void readsTheDeviceDirectlyAndNeverStartsGeteventListener() throws Exception {
        make(true, pipeOpener()).start();
        until("listening", () -> logged("listening directly on /dev/input/event0 [gpio_keys] (3x Vol Down)"));
        assertEquals("only getevent -lp was spawned", 1, spawned.size());
        Pipe p = pipes.get("/dev/input/event0");
        clock.addAll(Arrays.asList(1000L, 1300L, 1600L));
        for (int i = 0; i < 3; i++) { press(p, true, 114, 1); press(p, true, 114, 0); }
        until("paused", () -> control.manualPaused());
        assertTrue(log.toString(), logged("volume-toggle: 3x Vol Down -> PAUSED"));
        clock.addAll(Arrays.asList(9000L, 9300L, 9600L));
        for (int i = 0; i < 3; i++) { press(p, true, 114, 1); press(p, true, 114, 0); }
        until("resumed", () -> !control.manualPaused());
        assertEquals(Control.State.RUNNING, control.state());
    }

    @Test public void worksWith32BitRecordsAndSplitReads() throws Exception {
        make(false, pipeOpener()).start();
        until("listening", () -> logged("listening directly"));
        Pipe p = pipes.get("/dev/input/event0");
        clock.addAll(Arrays.asList(1000L, 1300L, 1600L));
        byte[] down = InputEventParserTest.rec(false, 1, 114, 1);
        for (int i = 0; i < 3; i++) {
            for (byte b : down) p.send(new byte[] {b}); // one byte at a time
            press(p, false, 114, 0);
        }
        until("paused", () -> control.manualPaused());
    }

    @Test public void releasesRepeatsVolumeUpAndTouchAreIgnored() throws Exception {
        make(true, pipeOpener()).start();
        until("listening", () -> logged("listening directly"));
        Pipe p = pipes.get("/dev/input/event0");
        clock.addAll(Arrays.asList(1000L, 1100L, 1200L, 1300L));
        for (int i = 0; i < 6; i++) press(p, true, 114, 0);
        for (int i = 0; i < 6; i++) press(p, true, 114, 2);
        for (int i = 0; i < 6; i++) press(p, true, 115, 1);
        p.send(InputEventParserTest.rec(true, 3, 53, 400));
        p.send(InputEventParserTest.rec(true, 1, 0x14a, 1));
        press(p, true, 114, 1);
        press(p, true, 114, 1);
        Thread.sleep(300);
        assertFalse(control.manualPaused());
    }

    @Test public void keySinkSeesEachVolumeEventForTheProbe() throws Exception {
        List<String> seen = Collections.synchronizedList(new ArrayList<>());
        VolumeToggle v = make(true, pipeOpener());
        v.keySink = k -> seen.add(k.toString());
        v.start();
        until("listening", () -> logged("listening directly"));
        Pipe p = pipes.get("/dev/input/event0");
        press(p, true, 114, 1);
        press(p, true, 114, 0);
        press(p, true, 115, 1);
        until("three events", () -> seen.size() == 3);
        assertEquals(Arrays.asList("KEY_VOLUMEDOWN DOWN", "KEY_VOLUMEDOWN UP", "KEY_VOLUMEUP DOWN"), new ArrayList<>(seen));
    }

    @Test public void closeClosesTheDeviceStream() throws Exception {
        make(true, pipeOpener()).start();
        until("listening", () -> logged("listening directly"));
        vt.close();
        until("stream closed", () -> pipes.get("/dev/input/event0").closed.get());
    }

    @Test public void fallsBackToGeteventWhenTheDeviceCannotBeOpened() throws Exception {
        List<VolumeToggleTest.Fake> live = Collections.synchronizedList(new ArrayList<>());
        VolumeToggle.Spawner spawner = cmd -> {
            spawned.add(Arrays.asList(cmd));
            VolumeToggleTest.Fake f = new VolumeToggleTest.Fake();
            if (cmd[1].equals("-lp")) return f.say(LP).finish(0);
            live.add(f);
            return f;
        };
        vt = new VolumeToggle(control, spawner, path -> { throw new IOException("Permission denied"); }, true, log::add, () -> 0L);
        vt.startupMs = 150;
        vt.start();
        until("fallback", () -> logged("listening via getevent (3x Vol Down)"));
        assertTrue(log.toString(), logged("could not open the device file directly (/dev/input/event0: java.io.IOException: Permission denied), falling back to getevent -l"));
        assertEquals(Arrays.asList("getevent", "-l", "/dev/input/event0"), spawned.get(1));
    }

    @Test public void endOfStreamRestartsAndReopens() throws Exception {
        List<Pipe> made = Collections.synchronizedList(new ArrayList<>());
        make(true, path -> { Pipe p = new Pipe(); made.add(p); return p.in; }).start();
        until("listening", () -> logged("listening directly"));
        made.get(0).out.close(); // device stream ends
        until("restart", () -> logged("the input reader ended, restarting"));
        until("reopened", () -> made.size() == 2);
        until("listening again", () -> { int n = 0; synchronized (log) { for (String l : log) if (l.contains("listening directly")) n++; } return n == 2; });
        clock.addAll(Arrays.asList(1000L, 1300L, 1600L));
        for (int i = 0; i < 3; i++) press(made.get(1), true, 114, 1);
        until("paused", () -> control.manualPaused());
    }
}
