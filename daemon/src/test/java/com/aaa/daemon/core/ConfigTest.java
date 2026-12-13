package com.aaa.daemon.core;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.File;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import org.junit.Test;

public class ConfigTest {
    private static final String FIXTURE = "{\"screen\":[960,2142],\"interval\":0.25,\"jitter\":20,\"modes\":{\"f\":{"
        + "\"defaultTapX\":481,\"defaultTapY\":1832,\"maxY\":1960,"
        + "\"steps\":[{\"name\":\"zone_minigame\",\"type\":\"zone\",\"bbox\":[244,1558,732,1613],"
        + "\"miss\":{\"bbox\":[466,570,580,650],\"color\":\"#FD4544\",\"tolerance\":45,\"minPixels\":200},"
        + "\"autoTune\":{\"enabled\":true,\"step\":0.01,\"min\":0,\"max\":0.25}},"
        + "{\"name\":\"start\",\"type\":\"tap\",\"stepIdentifier\":\"start.png\"},"
        + "{\"name\":\"reel\",\"type\":\"tap\",\"stepIdentifier\":\"reel.png\",\"jitter\":[20,4]},"
        + "{\"name\":\"reward\",\"type\":\"tap\",\"stepIdentifier\":\"reward.png\",\"tapX\":483,\"tapY\":1937}],"
        + "\"idle\":{\"condition\":[\"notOnScreen\",\"bar.png\"]}}}}";

    private static Map<String, Object> demoF() throws Exception {
        return Config.flatten(Config.load(new File(TestSupport.demo(), "config.json")), "buttons");
    }

    private static Map<String, Object> fixtureF() {
        return Config.flatten(Config.map(Json.parse(FIXTURE)), "f");
    }

    @Test public void parsesTheDemoConfig() throws Exception {
        Map<String, Object> f = demoF();
        assertEquals(Arrays.asList(1080.0, 2400.0), f.get("screen"));
        assertEquals(0.25, Config.num(f.get("interval")), 0);
        assertEquals(12.0, Config.num(f.get("jitter")), 0);
        assertEquals("com.android.settings", Config.appPackage(f));
        List<Map<String, Object>> steps = Config.steps(f);
        assertEquals(2, steps.size());
        assertEquals("search", steps.get(0).get("name"));
        assertEquals("images/search_icon.png", steps.get(0).get("stepIdentifier"));
        assertEquals(Arrays.asList("notOnScreen", "images/search_icon.png"), Config.map(f.get("idle")).get("condition"));
        Config.checkSteps("buttons", f);
        for (Map<String, Object> step : steps) {
            assertTrue(new File(TestSupport.demo(), (String) step.get("stepIdentifier")).isFile());
        }
    }

    @Test public void parsesAZoneStepConfig() {
        Map<String, Object> f = fixtureF();
        List<Map<String, Object>> steps = Config.steps(f);
        assertEquals(4, steps.size());
        Map<String, Object> zone = steps.get(0);
        assertEquals("zone", zone.get("type"));
        assertEquals(Arrays.asList(244.0, 1558.0, 732.0, 1613.0), zone.get("bbox"));
        assertEquals("#FD4544", Config.map(zone.get("miss")).get("color"));
        assertEquals(Boolean.TRUE, Config.map(zone.get("autoTune")).get("enabled"));
        assertEquals(Arrays.asList("notOnScreen", "bar.png"), Config.map(f.get("idle")).get("condition"));
        Config.checkSteps("f", f);
    }

    @Test public void theDemoZoneExampleLoads() throws Exception {
        Map<String, Object> z = Config.flatten(Config.load(new File(TestSupport.demo(), "config.json")), "zone_example");
        assertEquals("zone", Config.steps(z).get(0).get("type"));
        Config.checkSteps("zone_example", z);
    }

    @Test public void sameScreenIsANoOp() {
        Map<String, Object> f = fixtureF();
        assertSame(f, Config.scaleToScreen(f, 960, 2142));
        assertArrayEquals(new double[] {1, 1}, Config.screenScale(f, 960, 2142), 0);
    }

    @Test public void scalesTo1080x2400LikeWalkPy() {
        Map<String, Object> s = Config.scaleToScreen(fixtureF(), 1080, 2400);
        assertEquals(541.0, Config.num(s.get("defaultTapX")), 0);
        assertEquals(2053.0, Config.num(s.get("defaultTapY")), 0); // 1832 * 2400 / 2142 = 2052.66
        assertEquals(2196.0, Config.num(s.get("maxY")), 0);
        List<Map<String, Object>> steps = Config.steps(s);
        Map<String, Object> zone = steps.get(0);
        // Python round() is half-to-even: 274.5 -> 274, 823.5 -> 824.
        assertEquals(Arrays.asList(274.0, 1746.0, 824.0, 1807.0), zone.get("bbox"));
        Map<String, Object> miss = Config.map(zone.get("miss"));
        assertEquals(Arrays.asList(524.0, 639.0, 652.0, 728.0), miss.get("bbox"));
        assertEquals(252.0, Config.num(miss.get("minPixels")), 0);
        assertEquals(1.125, Config.num(zone.get("_scale_x")), 1e-12);
        assertEquals(Arrays.asList(22.0, 4.0), steps.get(2).get("jitter"));
        assertEquals(543.0, Config.num(steps.get(3).get("tapX")), 0);
        assertEquals(2170.0, Config.num(steps.get(3).get("tapY")), 0);
        assertEquals(Arrays.asList(22.0, 22.0), s.get("jitter")); // sx != sy, so one number becomes two
    }

    @Test public void rejectsABadScreen() {
        try {
            Config.screenScale(Config.map(Json.parse("{\"screen\":[960]}")), 1080, 2400);
            fail();
        } catch (IllegalArgumentException e) {
            assertTrue(e.getMessage().startsWith("screen must be"));
        }
    }

    @Test public void modeOverridesScreen() {
        Map<String, Object> root = Config.map(Json.parse("{\"screen\":[960,2142],\"modes\":{\"x\":{\"screen\":[1080,2400]}}}"));
        assertEquals(Arrays.asList(1080.0, 2400.0), Config.flatten(root, "x").get("screen"));
    }

    @Test public void unknownModeListsModes() {
        try {
            Config.flatten(Config.map(Json.parse("{\"modes\":{\"aa\":{},\"f\":{}}}")), "zz");
            fail();
        } catch (IllegalArgumentException e) {
            assertEquals("No mode 'zz'. Modes: aa, f.", e.getMessage());
        }
    }

    @Test public void pressRanges() {
        assertArrayEquals(new double[] {0.025, 0.040}, Config.pressRange(null, null), 0);
        assertArrayEquals(new double[] {0.02, 0.05}, Config.pressRange(Json.parse("{\"min\":0.05,\"max\":0.02}"), null), 1e-12);
        assertArrayEquals(new double[] {0.025, 0.035}, Config.pressRange(0.03, 0.005), 1e-12);
        try {
            Config.pressRange(0.01, 0.02);
            fail();
        } catch (IllegalArgumentException e) {
            assertEquals("pressDuration must be more than 0 seconds.", e.getMessage());
        }
    }

    @Test public void stepChecks() {
        try {
            Config.checkSteps("f", Config.map(Json.parse("{\"defaultTapX\":1,\"defaultTapY\":1,\"steps\":[{\"name\":\"a\",\"type\":\"tap\"}]}")));
            fail();
        } catch (IllegalArgumentException e) {
            assertEquals("a needs a stepIdentifier.", e.getMessage());
        }
        try {
            Config.checkSteps("aa", Config.map(Json.parse("{\"rules\":[]}")));
            fail();
        } catch (IllegalArgumentException e) {
            assertTrue(e.getMessage().startsWith("aa has no steps."));
        }
    }

    @Test public void jsonRoundTrip() {
        Object v = Json.parse("{\"b\":[1,2.5,\"x\\\"y\",true,null],\"a\":{\"z\":-3e2}}");
        assertEquals("{\"a\":{\"z\":-300},\"b\":[1,2.5,\"x\\\"y\",true,null]}", Json.write(v));
    }
}
