package com.aaa.daemon.core;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import org.junit.Test;

/** A synthetic bobber in the real demo box: 60 fps with timestamp jitter and a true tap latency. */
public class ZoneEngineTest {
    static final int BG = 0x1E2A6E, ZONE = 0xFFD43B, TARGET = 0xE0301A, MISS = 0xFD4544;
    static final int X0 = 244, Y0 = 1558, X1 = 732, Y1 = 1613;
    static final double LEFT = 5, RIGHT = 482; // bobber centre turns around here

    static Map<String, Object> step(double timing, boolean miss) {
        Map<String, Object> s = new LinkedHashMap<>();
        s.put("name", "zone_minigame");
        s.put("type", "zone");
        s.put("bbox", Arrays.<Object>asList(244.0, 1558.0, 732.0, 1613.0));
        int[] bg = ColorUtil.hsvTriple(BG);
        s.put("active", Arrays.<Object>asList((double) bg[0], (double) bg[1], (double) bg[2]));
        s.put("zone", "#FFD43B");
        s.put("targetColor", "#E0301A");
        s.put("score", 0.65);
        s.put("timing", timing);
        if (miss) {
            s.put("miss", Json.parse("{\"bbox\":[466,570,580,650],\"color\":\"#FD4544\",\"tolerance\":45,\"minPixels\":200}"));
            s.put("autoTune", Json.parse("{\"enabled\":true,\"step\":0.01,\"min\":0.0,\"max\":0.25}"));
        }
        return s;
    }

    /** The bobber's centre at t, bouncing between LEFT and RIGHT at speed px/s, starting at start moving right. */
    static double pos(double t, double speed, double start) {
        double len = RIGHT - LEFT;
        double s = ((start - LEFT) + speed * t) % (2 * len);
        return LEFT + (s < len ? s : 2 * len - s);
    }

    static final class Sim {
        final RgbImage frame = new RgbImage(960, 1700);
        final ZoneEngine engine;
        final double speed, start, latency;
        int zlo, zhi;
        final Random rnd = new Random(42);
        final List<double[]> taps = new ArrayList<>(); // send time, landing position, direction
        final List<ZoneEngine.Reading> log = new ArrayList<>();
        int k;
        double t;

        Sim(Map<String, Object> step, int zlo, int zhi, double speed, double start, double latency) throws Exception {
            engine = new ZoneEngine(step, 1.0, null);
            this.zlo = zlo;
            this.zhi = zhi;
            this.speed = speed;
            this.start = start;
            this.latency = latency;
        }

        ZoneEngine.Reading next(boolean miss) {
            t = k++ / 60.0 + rnd.nextGaussian() * 0.0015;
            frame.fill(X0, Y0, X1, Y1, BG);
            frame.fill(X0 + zlo, Y0 + 15, X0 + zhi + 1, Y0 + 40, ZONE);
            int lo = (int) Math.round(pos(t, speed, start) - 4.5);
            frame.fill(X0 + lo, Y0 + 5, X0 + lo + 10, Y0 + 50, TARGET);
            frame.fill(466, 570, 580, 650, miss ? MISS : 0);
            ZoneEngine.Reading r = engine.update(frame, t);
            if (r.entered) {
                double land = t + r.delay + latency;
                taps.add(new double[] {t + r.delay, pos(land, speed, start), Math.signum(r.vx)});
            }
            return r;
        }

        void runUntil(double end) {
            while (k / 60.0 < end) next(false);
        }

        int crossings(double from, double to) {
            double mid = (zlo + zhi) / 2.0;
            int n = 0;
            double prev = pos(from, speed, start) - mid;
            for (double s = from + 0.001; s < to; s += 0.001) {
                double d = pos(s, speed, start) - mid;
                if (d * prev < 0) n++;
                prev = d;
            }
            return n;
        }

        int hits() {
            int n = 0;
            for (double[] tap : taps) if (tap[1] >= zlo && tap[1] <= zhi) n++;
            return n;
        }
    }

    private static void playsEveryPass(int zlo, int zhi, double speed, double start) throws Exception {
        double latency = 0.03;
        Sim sim = new Sim(step(latency, false), zlo, zhi, speed, start, latency);
        sim.runUntil(5.0);
        int crossings = sim.crossings(0.15, 5.0 - 0.1);
        String where = zlo + "-" + zhi + " at " + speed + "px/s";
        assertEquals("taps, one per pass, " + where, crossings, sim.taps.size());
        assertEquals("taps that landed inside, " + where, sim.taps.size(), sim.hits());
        boolean right = false, left = false;
        for (double[] tap : sim.taps) {
            right |= tap[2] > 0;
            left |= tap[2] < 0;
        }
        assertTrue("both directions, " + where, right && left);
    }

    @Test public void tinyZoneEveryPassBothDirections() throws Exception {
        for (double speed : new double[] {400, 600, 800}) playsEveryPass(238, 249, speed, LEFT);
    }

    @Test public void tinyZoneStartingRightToLeft() throws Exception {
        // Starting at the far end of the period means the first pass runs right to left.
        playsEveryPass(238, 249, 600, RIGHT + 0.0);
        playsEveryPass(300, 311, 600, RIGHT);
    }

    @Test public void wideZoneEveryPass() throws Exception {
        playsEveryPass(150, 330, 600, LEFT);
    }

    @Test public void zoneJumpIsAHitAndRearms() throws Exception {
        Sim sim = new Sim(step(0.03, true), 238, 249, 600, LEFT, 0.03);
        while (sim.taps.isEmpty()) sim.next(false);
        double tapAt = sim.taps.get(0)[0];
        while (sim.t < tapAt + 0.08) sim.next(false);
        sim.zlo = 380;
        sim.zhi = 391;
        String outcome = null;
        for (int i = 0; i < 5 && outcome == null; i++) outcome = sim.next(false).outcome;
        assertEquals("hit", outcome);
        sim.runUntil(sim.t + 0.4);
        assertEquals("the new zone is played on the same pass", 2, sim.taps.size());
        assertTrue(sim.taps.get(1)[1] >= 380 && sim.taps.get(1)[1] <= 391);
    }

    @Test public void lateMissMovesTimingLater() throws Exception {
        Sim sim = new Sim(step(0.03, true), 238, 249, 600, LEFT, 0.03);
        while (sim.taps.isEmpty()) sim.next(false);
        double flashAt = sim.t + 0.2;
        while (sim.t < flashAt) sim.next(false);
        List<ZoneEngine.Reading> misses = new ArrayList<>();
        for (int i = 0; i < 10; i++) {
            ZoneEngine.Reading r = sim.next(true);
            if (r.miss) misses.add(copy(r));
        }
        assertEquals("one miss per flash", 1, misses.size());
        assertEquals("miss", misses.get(0).outcome);
        assertEquals("late", misses.get(0).missReason);
        assertEquals(0.04, sim.engine.timing(), 1e-9);
    }

    @Test public void earlyMissMovesTimingEarlier() throws Exception {
        Sim sim = new Sim(step(0.03, true), 238, 249, 600, LEFT, 0.03);
        while (sim.taps.isEmpty()) sim.next(false);
        ZoneEngine.Reading r = sim.next(true);
        assertTrue(r.miss);
        assertEquals("early", r.missReason);
        assertEquals(0.02, sim.engine.timing(), 1e-9);
    }

    @Test public void autoTuneClampsAtMin() throws Exception {
        Sim sim = new Sim(step(0.0, true), 238, 249, 600, LEFT, 0.0);
        while (sim.taps.isEmpty()) sim.next(false);
        ZoneEngine.Reading r = sim.next(true);
        assertEquals("early", r.missReason);
        assertEquals(0.0, sim.engine.timing(), 0);
    }

    @Test public void missDebounce() throws Exception {
        Sim sim = new Sim(step(0.03, true), 100, 111, 600, 300, 0.03);
        for (int i = 0; i < 6; i++) sim.next(false);
        int shown = 0;
        ZoneEngine.Reading first = null;
        for (int i = 0; i < 6; i++) {
            ZoneEngine.Reading r = sim.next(true);
            if (r.miss) {
                shown++;
                if (first == null) first = copy(r);
            }
        }
        assertEquals(1, shown);
        assertNull("no tap to blame", first.outcome);
        sim.next(false);
        sim.next(false);
        assertFalse("inside the refractory time", sim.next(true).miss);
        sim.next(false);
        sim.next(false);
        while (sim.t < 0.6) sim.next(false);
        assertTrue("after it", sim.next(true).miss);
    }

    @Test public void bounceReversalResetsTheFit() throws Exception {
        Sim sim = new Sim(step(0.03, false), 100, 111, 600, 400, 0.03);
        double vxBefore = 0, vxAfter = 0;
        for (int i = 0; i < 60; i++) {
            ZoneEngine.Reading r = sim.next(false);
            if (sim.t < 0.1) vxBefore = r.vx;
            if (sim.t > 0.25 && sim.t < 0.3) vxAfter = r.vx;
        }
        assertTrue(vxBefore > 500);
        assertTrue("the fit turns with the bobber within a few frames", vxAfter < -500);
    }

    static ZoneEngine.Reading copy(ZoneEngine.Reading r) {
        ZoneEngine.Reading c = new ZoneEngine.Reading();
        c.miss = r.miss;
        c.outcome = r.outcome;
        c.missReason = r.missReason;
        c.timing = r.timing;
        c.timingWas = r.timingWas;
        return c;
    }
}
