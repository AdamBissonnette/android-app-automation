package com.aaa.daemon.core;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import org.junit.Test;

public class UpdateManifestTest {
    static final String TOKEN = "test-token-0123456789abcdef";
    static final String SHA = "ab".repeat(32), CSHA = "cd".repeat(32);
    // Made by tools/update_server.py, so Java and Python agree on the signed text.
    static final String PY_SIG = "5b89a3d58b0e9f6f9c9257709ca08d3f2ef8d361d2e9fec45b0272a5ad7ed52e";
    static final String PY_SIG_CONFIG = "f905111cd99648fd961f32c7ced12b7828f0f40459c3295c42a81d3a334ccfa8";
    static final String PY_REQUEST_SIG = "474a4ec3b407633e8471ce2a63a76356bb7c5fd54c752d2c6cdf87463e166891";

    static String json(String version, String sha, long size, String sig) {
        return "{\"version\":\"" + version + "\",\"sha256\":\"" + sha + "\",\"size\":" + size + ",\"signature\":\"" + sig + "\"}";
    }

    @Test public void matchesThePythonServer() {
        UpdateManifest m = UpdateManifest.parse(json("20261213.101500", SHA, 12345, PY_SIG));
        assertEquals("aaa-manifest-v1\n20261213.101500\n" + SHA + "\n12345\n-", m.signingString());
        assertTrue(m.verify(TOKEN));
        String withConfig = "{\"version\":\"20261213.101500\",\"sha256\":\"" + SHA + "\",\"size\":12345,\"config\":{\"sha256\":\"" + CSHA
            + "\",\"size\":777},\"signature\":\"" + PY_SIG_CONFIG + "\"}";
        UpdateManifest c = UpdateManifest.parse(withConfig);
        assertEquals(CSHA, c.configSha256);
        assertEquals(777, c.configSize);
        assertTrue(c.verify(TOKEN));
        assertEquals(PY_REQUEST_SIG, UpdateManifest.signRequest(TOKEN, "GET", "/manifest.json", 1700000000L));
    }

    @Test public void aWrongTokenOrChangedFieldFailsTheSignature() {
        UpdateManifest m = UpdateManifest.parse(json("20261213.101500", SHA, 12345, PY_SIG));
        assertFalse(m.verify("another-token-0123456789abcdef"));
        assertFalse(UpdateManifest.parse(json("20261213.101501", SHA, 12345, PY_SIG)).verify(TOKEN));
        assertFalse(UpdateManifest.parse(json("20261213.101500", "ac".repeat(32), 12345, PY_SIG)).verify(TOKEN));
        assertFalse(UpdateManifest.parse(json("20261213.101500", SHA, 12346, PY_SIG)).verify(TOKEN));
        // A signature made for a manifest without a config does not cover one added later.
        String added = "{\"version\":\"20261213.101500\",\"sha256\":\"" + SHA + "\",\"size\":12345,\"config\":{\"sha256\":\"" + CSHA
            + "\",\"size\":777},\"signature\":\"" + PY_SIG + "\"}";
        assertFalse(UpdateManifest.parse(added).verify(TOKEN));
    }

    private static void rejects(String json, String fragment) {
        try {
            UpdateManifest.parse(json);
            fail("accepted " + json);
        } catch (IllegalArgumentException e) {
            assertTrue(e.getMessage(), e.getMessage().contains(fragment));
        }
    }

    @Test public void rejectsBadShapes() {
        rejects("nope", "not JSON");
        rejects("[1]", "not a JSON object");
        rejects(json("1 2", SHA, 10, PY_SIG), "version");
        rejects(json("1.0", "xyz", 10, PY_SIG), "sha256");
        rejects(json("1.0", SHA, 0, PY_SIG), "size");
        rejects(json("1.0", SHA, 70L * 1024 * 1024, PY_SIG), "size");
        rejects(json("1.0", SHA, 10, "short"), "not signed");
        rejects("{\"version\":\"1.0\",\"sha256\":\"" + SHA + "\",\"size\":10}", "not signed");
    }

    @Test public void constantEqualsComparesText() {
        assertTrue(UpdateManifest.constantEquals("abc", "abc"));
        assertFalse(UpdateManifest.constantEquals("abc", "abd"));
        assertFalse(UpdateManifest.constantEquals("abc", "abcd"));
        assertNull(UpdateManifest.parse(json("1.0", SHA, 10, PY_SIG)).configSha256);
    }
}
