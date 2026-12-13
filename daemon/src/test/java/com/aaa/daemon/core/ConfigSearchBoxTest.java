package com.aaa.daemon.core;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.fail;

import java.util.Arrays;
import java.util.List;
import java.util.Map;
import org.junit.Test;

public class ConfigSearchBoxTest {
    private static final String CFG = "{\"screen\":[960,2142],\"idleProbe\":0.1,\"modes\":{\"f\":{\"defaultTapX\":481,\"defaultTapY\":1832,"
        + "\"idle\":{\"searchBox\":[200,1500,760,1700],\"condition\":[\"notOnScreen\",\"a.png\"]},"
        + "\"steps\":[{\"name\":\"start\",\"type\":\"tap\",\"stepIdentifier\":\"s.png\",\"searchBox\":[300,1700,660,1960]},"
        + "{\"name\":\"reel\",\"type\":\"tap\",\"stepIdentifier\":\"r.png\"}]}}}";

    private static Map<String, Object> flat() { return Config.flatten(Config.map(Json.parse(CFG)), "f"); }

    @Test public void parsesBoxesAndLeavesOthersNull() {
        List<Map<String, Object>> steps = Config.steps(flat());
        assertArrayEquals(new int[] {300, 1700, 660, 1960}, Config.searchBox(steps.get(0)));
        assertNull(Config.searchBox(steps.get(1)));
        assertArrayEquals(new int[] {200, 1500, 760, 1700}, Config.searchBox(Config.map(flat().get("idle"))));
        assertEquals(0.1, Config.idleProbe(flat()), 0);
        Config.checkSteps("f", flat());
    }

    @Test public void idleProbeDefaultsTo50ms() {
        assertEquals(0.05, Config.idleProbe(Config.map(Json.parse("{}"))), 0);
    }

    @Test public void scalesWithScreenLikeOtherBoxes() {
        Map<String, Object> s = Config.scaleToScreen(flat(), 1920, 4284); // exactly 2x
        assertArrayEquals(new int[] {600, 3400, 1320, 3920}, Config.searchBox(Config.steps(s).get(0)));
        assertArrayEquals(new int[] {400, 3000, 1520, 3400}, Config.searchBox(Config.map(s.get("idle"))));
        assertNull(Config.searchBox(Config.steps(s).get(1)));
        // The original is untouched.
        assertArrayEquals(new int[] {300, 1700, 660, 1960}, Config.searchBox(Config.steps(flat()).get(0)));
    }

    @Test public void scalesProportionallyOnAnotherAspect() {
        Map<String, Object> s = Config.scaleToScreen(flat(), 1080, 2400);
        int[] b = Config.searchBox(Config.steps(s).get(0));
        assertEquals((int) Math.rint(300 * 1.125), b[0]);
        assertEquals((int) Math.rint(1700 * 2400 / 2142.0), b[1]);
        assertEquals((int) Math.rint(660 * 1.125), b[2]);
        assertEquals((int) Math.rint(1960 * 2400 / 2142.0), b[3]);
    }

    @Test public void rejectsBadBoxes() {
        for (String bad : new String[] {"[1,2,3]", "[1,2,3,\"x\"]", "[10,10,5,50]", "[10,10,50,10]", "5"}) {
            try {
                Config.checkSteps("f", Config.flatten(Config.map(Json.parse("{\"modes\":{\"f\":{\"defaultTapX\":1,\"defaultTapY\":1,\"steps\":[{\"name\":\"a\",\"type\":\"tap\","
                    + "\"stepIdentifier\":\"x.png\",\"searchBox\":" + bad + "}]}}}")), "f"));
                fail(bad);
            } catch (IllegalArgumentException e) {
                if (!e.getMessage().startsWith("a searchBox")) throw e;
            }
        }
        try {
            Config.checkSteps("f", Config.flatten(Config.map(Json.parse("{\"modes\":{\"f\":{\"defaultTapX\":1,\"defaultTapY\":1,\"idle\":{\"x\":1,\"y\":1,\"searchBox\":[1]},"
                + "\"steps\":[{\"name\":\"a\",\"type\":\"tap\",\"stepIdentifier\":\"x.png\"}]}}}")), "f"));
            fail();
        } catch (IllegalArgumentException e) {
            assertEquals("f idle searchBox must be [x1, y1, x2, y2].", e.getMessage());
        }
    }

    @Test public void theDemoConfigStillLoads() throws Exception {
        Map<String, Object> f = Config.flatten(Config.load(new java.io.File(TestSupport.demo(), "config.json")), "buttons");
        Config.checkSteps("buttons", f);
        for (Map<String, Object> step : Config.steps(f)) assertArrayEquals(new int[] {40, 120, 1040, 520}, 
            "clear".equals(step.get("name")) ? new int[] {40, 120, 1040, 520} : Config.searchBox(step));
        assertArrayEquals(new int[] {800, 120, 1060, 520}, Config.searchBox(Config.steps(f).get(1)));
        assertEquals(0.05, Config.idleProbe(f), 0);
        assertEquals(Arrays.asList(1080.0, 2400.0), f.get("screen"));
    }
}
