package com.aaa.daemon.core;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.fail;

import java.util.Map;
import org.junit.Test;

public class ConfigAppPortTest {
    private static Map<String, Object> flat(String json, String mode) {
        return Config.flatten(Config.map(Json.parse(json)), mode);
    }

    @Test public void topLevelAppReachesTheMode() {
        Map<String, Object> f = flat("{\"app\":\"com.example.game\",\"modes\":{\"f\":{}}}", "f");
        assertEquals("com.example.game", Config.appPackage(f));
    }

    @Test public void packageIsAnAlias() {
        assertEquals("com.example.game", Config.appPackage(flat("{\"package\":\" com.example.game \",\"modes\":{\"f\":{}}}", "f")));
    }

    @Test public void appBeatsPackageWhenBothSet() {
        assertEquals("com.a", Config.appPackage(flat("{\"app\":\"com.a\",\"package\":\"com.b\",\"modes\":{\"f\":{}}}", "f")));
    }

    @Test public void modeOverridesTopLevel() {
        String j = "{\"app\":\"com.top\",\"modes\":{\"f\":{\"package\":\"com.mode\"},\"g\":{}}}";
        assertEquals("com.mode", Config.appPackage(flat(j, "f")));
        assertEquals("com.top", Config.appPackage(flat(j, "g")));
    }

    @Test public void blankOrMissingIsNone() {
        assertNull(Config.appPackage(flat("{\"modes\":{\"f\":{}}}", "f")));
        assertNull(Config.appPackage(flat("{\"app\":\"  \",\"modes\":{\"f\":{}}}", "f")));
        assertNull(Config.appPackage(flat("{\"app\":\"\",\"package\":\"\",\"modes\":{\"f\":{}}}", "f")));
    }

    @Test public void badAppIsRejected() {
        for (String bad : new String[] {"\"com/x\"", "\"has space\"", "5", "\"com..x\""}) {
            try {
                Config.appPackage(flat("{\"app\":" + bad + ",\"modes\":{\"f\":{}}}", "f"));
                fail(bad);
            } catch (IllegalArgumentException expected) {
                // good
            }
        }
    }

    @Test public void portDefaultsAndOverrides() {
        assertEquals(8765, Config.port(flat("{\"modes\":{\"f\":{}}}", "f"), null));
        assertEquals(9000, Config.port(flat("{\"port\":9000,\"modes\":{\"f\":{}}}", "f"), null));
        assertEquals(9100, Config.port(flat("{\"port\":9000,\"modes\":{\"f\":{\"port\":9100}}}", "f"), null));
        assertEquals("the command line wins", 7000, Config.port(flat("{\"port\":9000,\"modes\":{\"f\":{}}}", "f"), 7000));
        assertEquals(0, Config.port(flat("{\"port\":0,\"modes\":{\"f\":{}}}", "f"), null));
        assertEquals("--port 0 turns it off", 0, Config.port(flat("{\"port\":9000,\"modes\":{\"f\":{}}}", "f"), 0));
    }

    @Test public void badPortIsRejected() {
        for (String bad : new String[] {"-1", "70000", "80.5", "\"80\""}) {
            try {
                Config.port(flat("{\"port\":" + bad + ",\"modes\":{\"f\":{}}}", "f"), null);
                fail(bad);
            } catch (IllegalArgumentException expected) {
                // good
            }
        }
    }

    @Test public void checkStepsValidatesThem() {
        Map<String, Object> f = flat("{\"app\":\"bad app\",\"modes\":{\"f\":{\"defaultTapX\":1,\"defaultTapY\":1,\"steps\":[{\"name\":\"a\",\"type\":\"tap\",\"stepIdentifier\":\"x.png\"}]}}}", "f");
        try {
            Config.checkSteps("f", f);
            fail();
        } catch (IllegalArgumentException e) {
            // a bad reload keeps the old config
        }
    }
}
