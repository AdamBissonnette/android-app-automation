package com.aaa.daemon.core;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.util.Map;
import org.junit.Test;

public class VolumeConfigTest {
    private static Map<String, Object> flat(String json, String mode) {
        return Config.flatten(Config.map(Json.parse(json)), mode);
    }

    @Test public void onByDefault() {
        assertTrue(Config.volumeToggle(flat("{\"modes\":{\"f\":{}}}", "f")));
    }

    @Test public void falseDisablesItTopLevelOrPerMode() {
        assertFalse(Config.volumeToggle(flat("{\"volumeToggle\":false,\"modes\":{\"f\":{}}}", "f")));
        assertFalse(Config.volumeToggle(flat("{\"modes\":{\"f\":{\"volumeToggle\":false}}}", "f")));
    }

    @Test public void modeOverridesTopLevel() {
        String j = "{\"volumeToggle\":false,\"modes\":{\"f\":{\"volumeToggle\":true},\"g\":{}}}";
        assertTrue(Config.volumeToggle(flat(j, "f")));
        assertFalse(Config.volumeToggle(flat(j, "g")));
    }

    @Test public void mustBeABoolean() {
        for (String bad : new String[] {"\"no\"", "0", "[]"}) {
            Map<String, Object> f = flat("{\"volumeToggle\":" + bad + ",\"modes\":{\"f\":{\"defaultTapX\":1,\"defaultTapY\":1,\"steps\":[{\"name\":\"a\",\"type\":\"tap\",\"stepIdentifier\":\"x.png\"}]}}}", "f");
            try {
                Config.checkSteps("f", f);
                fail(bad);
            } catch (IllegalArgumentException e) {
                assertTrue(e.getMessage().contains("volumeToggle"));
            }
        }
    }

    @Test public void theRealDemoConfigIsOn() throws Exception {
        Map<String, Object> f = Config.flatten(Config.load(new java.io.File(TestSupport.demo(), "config.json")), "buttons");
        assertTrue(Config.volumeToggle(f));
    }
}
