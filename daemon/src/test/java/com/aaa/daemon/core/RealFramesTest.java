package com.aaa.daemon.core;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assume.assumeTrue;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Random;
import org.junit.Test;

/** Reference screenshots from a recorded session, checked against the numbers zone.py and cv2.matchTemplate give for them. */
public class RealFramesTest {
    private static File ref(String name) {
        File f = new File(TestSupport.localApp(), "output/f/references/" + name);
        assumeTrue("reference " + f + " is here", f.exists());
        return f;
    }

    private static ZoneEngine engine() throws Exception {
        Map<String, Object> f = Config.flatten(Config.load(new File(TestSupport.localApp(), "config.json")), "f");
        return new ZoneEngine(Config.steps(f).get(0), 1.0, TestSupport.LOADER);
    }

    @Test public void missFrameMatchesZonePy() throws Exception {
        RgbImage img = TestSupport.png(ref("_x_f_miss.png").getPath());
        ZoneEngine z = engine();
        ZoneEngine.Reading r1 = z.update(img, 1.0);
        assertEquals(0.9964, r1.score, 0.005);
        ZoneEngine.Reading r = z.update(img, 1.016);
        assertTrue(r.active);
        assertEquals(182, r.spanLo);
        assertEquals(390, r.spanHi);
        assertEquals(54, r.targetLo);
        assertEquals(92, r.targetHi);
        assertTrue(r.miss);
    }

    @Test public void barFrameMatchesZonePy() throws Exception {
        RgbImage img = TestSupport.png(ref("_3_f_bar.png").getPath());
        ZoneEngine z = engine();
        z.update(img, 1.0);
        ZoneEngine.Reading r = z.update(img, 1.016);
        assertTrue(r.active);
        assertEquals(1.0, r.score, 0.005);
        assertEquals(202, r.spanLo);
        assertEquals(410, r.spanHi);
        assertEquals(238, r.targetLo);
        assertEquals(282, r.targetHi);
        assertFalse(r.miss);
    }

    @Test public void startFrameIsNotTheMinigame() throws Exception {
        RgbImage img = TestSupport.png(ref("_1_f_start.png").getPath()); // skips first when the reference is absent
        ZoneEngine.Reading r = engine().update(img, 1.0);
        assertFalse(r.active);
        assertEquals(0.168, r.score, 0.02);
    }

    private static Locator.Match find(String frame, String button) throws Exception {
        Locator l = new Locator();
        l.begin(TestSupport.png(ref(frame).getPath()));
        return l.find(Locator.prepare(TestSupport.png("output/f/buttons/" + button + ".png")), 0.9);
    }

    private static void at(Locator.Match m, double score, int x, int y) {
        assertNotNull(m);
        assertEquals(score, m.score, 0.005);
        assertTrue("x " + m.x, Math.abs(m.x - x) <= 1);
        assertTrue("y " + m.y, Math.abs(m.y - y) <= 1);
    }

    @Test public void buttonsMatchCv2() throws Exception {
        at(find("_1_f_start.png", "_1_f_start"), 1.0, 481, 1832);
        at(find("_2_f_reward.png", "_3_f_reward"), 1.0, 483, 1937);
        at(find("_3_f_bar.png", "_3_f_reel"), 1.0, 483, 1838);
        at(find("_x_f_miss.png", "_3_f_reel"), 0.928, 483, 1838);
        at(find("_3_f_bar.png", "_3_f_bar"), 1.0, 488, 1585);
        assertNull(find("_3_f_bar.png", "_1_f_start"));
        assertNull(find("_1_f_start.png", "_3_f_reward"));
        assertNull(find("_x_f_miss.png", "_3_f_bar")); // 0.709 in cv2
    }

    @Test public void stepRunnerWalksStartRewardAndZone() throws Exception {
        ref("_2_f_reward.png");
        List<int[]> taps = new ArrayList<>();
        List<String> lines = new ArrayList<>();
        StepRunner runner = new StepRunner(new File(TestSupport.localApp(), "config.json"), "f", 960, 2142, TestSupport.LOADER,
            (x, y, hold, delay) -> {
                assertTrue(hold >= 0.025 && hold <= 0.040);
                taps.add(new int[] {x, y});
                return true;
            }, lines::add, new Random(1));
        runner.onFrame(TestSupport.png(ref("_1_f_start.png").getPath()), 10.0);
        assertEquals(1, taps.size());
        assertEquals(481, taps.get(0)[0]);
        assertEquals(1832, taps.get(0)[1]);
        runner.onFrame(TestSupport.png(ref("_2_f_reward.png").getPath()), 10.3);
        assertEquals(483, taps.get(taps.size() - 1)[0]);
        assertEquals(1937, taps.get(taps.size() - 1)[1]);
        runner.onFrame(TestSupport.png(ref("_3_f_bar.png").getPath()), 10.6);
        assertTrue(runner.playing());
        assertTrue(lines.toString(), lines.get(lines.size() - 1).startsWith("zone_minigame: on"));
    }
}
