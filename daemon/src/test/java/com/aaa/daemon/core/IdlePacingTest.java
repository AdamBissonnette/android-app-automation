package com.aaa.daemon.core;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assume.assumeTrue;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import org.junit.Test;

public class IdlePacingTest {
    private static RgbImage ref(String name) throws Exception {
        File f = new File(TestSupport.localApp(), "output/f/references/" + name);
        assumeTrue("reference " + f, f.exists());
        return TestSupport.png(f.getPath());
    }

    private static StepRunner runner(List<int[]> taps) throws Exception {
        return new StepRunner(new File(TestSupport.localApp(), "config.json"), "f", 960, 2142, TestSupport.LOADER,
            (x, y, hold, delay) -> { taps.add(new int[] {x, y}); return true; }, s -> {}, new Random(1));
    }

    @Test public void idleLooksAtAFractionOfTheFramesAndTheMinigameAtAll() throws Exception {
        RgbImage start = ref("_1_f_start.png"), bar = ref("_3_f_bar.png");
        List<int[]> taps = new ArrayList<>();
        StepRunner r = runner(taps);
        int wanted = 0, total = 0;
        double t = 10;
        for (int i = 0; i < 120; i++, t += 1 / 60.0) { // two seconds of 60 fps on the start screen
            total++;
            if (r.wants(t)) {
                wanted++;
                r.onFrame(start, t);
            }
        }
        System.out.println("IDLE frames looked at: " + wanted + " of " + total);
        assertTrue("looked at " + wanted, wanted < total / 2 && wanted >= 6);
        assertEquals("the start button was still tapped", 481, taps.get(0)[0]);
        assertTrue("a few of them when due", taps.size() >= 1);

        // The bar appears: from the first look at it, every frame is wanted.
        int look = 0;
        while (!r.wants(t) && look++ < 10) t += 1 / 60.0;
        r.onFrame(bar, t);
        assertTrue(r.playing());
        for (int i = 0; i < 60; i++) {
            t += 1 / 60.0;
            assertTrue("frame " + i + " of the minigame", r.wants(t));
            r.onFrame(bar, t);
        }
    }

    @Test public void theZoneIsFoundWithinTheProbeIntervalOfAppearing() throws Exception {
        RgbImage start = ref("_1_f_start.png"), bar = ref("_3_f_bar.png");
        StepRunner r = runner(new ArrayList<>());
        double t = 10;
        for (int i = 0; i < 30; i++, t += 1 / 60.0) if (r.wants(t)) r.onFrame(start, t);
        double appeared = t;
        while (!r.playing() && t - appeared < 1) {
            if (r.wants(t)) r.onFrame(bar, t);
            t += 1 / 60.0;
        }
        assertTrue(r.playing());
        assertTrue("took " + (t - appeared), t - appeared <= 0.07);
    }
}
