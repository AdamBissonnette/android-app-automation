package com.aaa.daemon.core;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assume.assumeTrue;

import java.io.File;
import org.junit.Test;

/** Local-first and boxed searches must give exactly the whole-screen answers on the reference screens. */
public class LocatorLocalFirstTest {
    private static final String[] BUTTONS = {"_1_f_start", "_3_f_reel", "_3_f_reward", "_3_f_bar"};
    private static final String[] FRAMES = {"_1_f_start.png", "_2_f_reward.png", "_3_f_bar.png", "_x_f_miss.png"};

    private static RgbImage frame(String name) throws Exception {
        File f = new File(TestSupport.localApp(), "output/f/references/" + name);
        assumeTrue("reference " + f, f.exists());
        return TestSupport.png(f.getPath());
    }

    private static Locator.Target target(String b) throws Exception {
        return Locator.prepare(TestSupport.png("output/f/buttons/" + b + ".png"));
    }

    @Test public void localFirstEqualsFullScanOnEveryReferencePair() throws Exception {
        for (String fr : FRAMES) {
            RgbImage img = frame(fr);
            for (String b : BUTTONS) {
                Locator full = new Locator();
                full.setLocalWindow(0);
                full.begin(img);
                Locator.Match want = full.find(target(b), 0.9);

                Locator local = new Locator();
                Locator.Target t = target(b);
                local.begin(img);
                Locator.Match first = local.find(t, 0.9); // learns where it is
                Locator.Match second = local.find(t, 0.9); // local window around that
                String what = fr + " / " + b;
                if (want == null) {
                    assertNull(what, first);
                    assertNull(what, second);
                } else {
                    assertNotNull(what, second);
                    assertEquals(what, want.x, second.x);
                    assertEquals(what, want.y, second.y);
                    assertEquals(what, want.score, second.score, 1e-9);
                    assertEquals(what, want.x, first.x);
                    assertTrue(what + " answered locally", local.localHits >= 1);
                    assertEquals(what + " no whole-screen scan the second time", 1, local.fullScans);
                }
            }
        }
    }

    @Test public void tapPointHintFindsTheButtonWithoutAWholeScreenScan() throws Exception {
        RgbImage img = frame("_1_f_start.png");
        Locator l = new Locator();
        l.begin(img);
        Locator.Match m = l.find(target("_1_f_start"), 0.9, null, 481, 1832);
        assertNotNull(m);
        assertEquals(481, m.x, 1);
        assertEquals(1832, m.y, 1);
        assertEquals(1, l.localHits);
        assertEquals(0, l.fullScans);
    }

    @Test public void aWrongHintFallsBackToTheWholeScreen() throws Exception {
        RgbImage img = frame("_1_f_start.png");
        Locator l = new Locator();
        l.begin(img);
        Locator.Match m = l.find(target("_1_f_start"), 0.9, null, 100, 300);
        assertNotNull(m);
        assertEquals(481, m.x, 1);
        assertEquals(1, l.localMisses);
        assertEquals(1, l.fullScans);
    }

    @Test public void aSearchBoxLimitsTheSearchAndNeverScansTheWholeScreen() throws Exception {
        RgbImage img = frame("_1_f_start.png");
        Locator l = new Locator();
        l.begin(img);
        Locator.Target t = target("_1_f_start");
        Locator.Match inside = l.find(t, 0.9, new int[] {300, 1700, 660, 1960}, -1, -1);
        assertNotNull(inside);
        assertEquals(481, inside.x, 1);
        assertEquals(1832, inside.y, 1);
        assertNull("the button is outside this box", l.find(t, 0.9, new int[] {0, 0, 960, 1200}, -1, -1));
        assertNull("a box smaller than the picture", l.find(t, 0.9, new int[] {300, 1700, 400, 1800}, -1, -1));
        assertEquals(0, l.fullScans);
        assertEquals(3, l.boxScans);
    }

    @Test public void timingLocalFirstVersusFullScreen() throws Exception {
        RgbImage img = frame("_1_f_start.png");
        Locator.Target t = target("_1_f_start");
        Locator full = new Locator();
        full.setLocalWindow(0);
        Locator local = new Locator();
        Locator boxed = new Locator();
        for (int i = 0; i < 6; i++) { // warm up the JIT
            full.begin(img); full.find(t, 0.9);
            local.begin(img); local.find(t, 0.9);
            boxed.begin(img); boxed.find(t, 0.9, new int[] {300, 1700, 660, 1960}, -1, -1);
        }
        int n = 40;
        long a = System.nanoTime();
        for (int i = 0; i < n; i++) { full.begin(img); full.find(t, 0.9); }
        long b = System.nanoTime();
        for (int i = 0; i < n; i++) { local.begin(img); local.find(t, 0.9); }
        long c = System.nanoTime();
        for (int i = 0; i < n; i++) { boxed.begin(img); boxed.find(t, 0.9, new int[] {300, 1700, 660, 1960}, -1, -1); }
        long d = System.nanoTime();
        double fullMs = (b - a) / 1e6 / n, localMs = (c - b) / 1e6 / n, boxMs = (d - c) / 1e6 / n;
        System.out.printf("TIMING button found: full-screen %.2f ms, local-first %.2f ms, searchBox %.2f ms per search%n", fullMs, localMs, boxMs);
        // A button that is not on screen still needs the whole screen without a box; with a box it is cheap.
        Locator.Target absent = target("_3_f_reward");
        long e = System.nanoTime();
        for (int i = 0; i < n; i++) { local.begin(img); local.find(absent, 0.9, null, 483, 1937); }
        long f = System.nanoTime();
        for (int i = 0; i < n; i++) { boxed.begin(img); boxed.find(absent, 0.9, new int[] {200, 1850, 760, 2040}, -1, -1); }
        long g = System.nanoTime();
        System.out.printf("TIMING button absent: whole screen (after local miss) %.2f ms, searchBox %.2f ms per search%n", (f - e) / 1e6 / n, (g - f) / 1e6 / n);
        assertTrue("local " + localMs + " vs full " + fullMs, localMs < fullMs);
        assertTrue("box " + boxMs + " vs full " + fullMs, boxMs < fullMs);
    }
}
