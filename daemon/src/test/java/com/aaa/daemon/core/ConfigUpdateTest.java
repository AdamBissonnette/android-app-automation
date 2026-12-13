package com.aaa.daemon.core;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.fail;

import java.io.File;
import java.util.HashMap;
import java.util.Map;
import org.junit.Test;

public class ConfigUpdateTest {
    private static Map<String, Object> with(String key, Object value) {
        Map<String, Object> m = new HashMap<>();
        m.put(key, value);
        return m;
    }

    @Test public void unsetOrEmptyMeansOff() {
        assertNull(Config.updateUrl(new HashMap<>()));
        assertNull(Config.updateUrl(with("updateUrl", "")));
        assertNull(Config.updateUrl(with("updateUrl", "  ")));
    }

    @Test public void acceptsAnOriginAndStripsTrailingSlashes() {
        assertEquals("http://192.168.1.20:8800", Config.updateUrl(with("updateUrl", "http://192.168.1.20:8800/")));
        assertEquals("https://mac.tailnet.ts.net:8800", Config.updateUrl(with("updateUrl", " https://mac.tailnet.ts.net:8800 ")));
        assertEquals("http://100.64.0.5", Config.updateUrl(with("updateUrl", "http://100.64.0.5")));
    }

    @Test public void rejectsAnythingElse() {
        for (Object bad : new Object[] {"ftp://x", "192.168.1.20:8800", "http://x/path", "http://x/?a=1", "http://", 5.0, "http://a b"}) {
            try {
                Config.updateUrl(with("updateUrl", bad));
                fail("accepted " + bad);
            } catch (IllegalArgumentException expected) {
                // fine
            }
        }
    }

    @Test public void tokenFileDefaultsBesideTheConfig() {
        File dir = new File("/data/local/tmp/aaa");
        assertEquals(new File(dir, "update-token").getPath(), Config.updateTokenFile(new HashMap<>(), dir));
        assertEquals(new File(dir, "secrets/t").getPath(), Config.updateTokenFile(with("updateTokenFile", "secrets/t"), dir));
        assertEquals("/x/t", Config.updateTokenFile(with("updateTokenFile", "/x/t"), dir));
    }

    @Test public void flattenCarriesTheTopLevelKeysUnlessTheModeSetsItsOwn() {
        Map<String, Object> mode = new HashMap<>();
        Map<String, Object> modes = with("f", mode);
        Map<String, Object> root = with("modes", modes);
        root.put("updateUrl", "http://a:1");
        root.put("updateTokenFile", "tok");
        assertEquals("http://a:1", Config.flatten(root, "f").get("updateUrl"));
        assertEquals("tok", Config.flatten(root, "f").get("updateTokenFile"));
        mode.put("updateUrl", "http://b:2");
        assertEquals("http://b:2", Config.flatten(root, "f").get("updateUrl"));
    }

    @Test public void checkStepsRejectsABadUpdateUrl() {
        Map<String, Object> flat = with("updateUrl", "nonsense");
        flat.put("steps", new java.util.ArrayList<>());
        try {
            Config.checkSteps("f", flat);
            fail();
        } catch (IllegalArgumentException e) {
            assertEquals("updateUrl must look like http://192.168.1.20:8800 (scheme, host and port, no path).", e.getMessage());
        }
    }
}
