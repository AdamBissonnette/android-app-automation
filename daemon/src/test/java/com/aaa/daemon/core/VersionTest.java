package com.aaa.daemon.core;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class VersionTest {
    @Test public void numbersCompareAsNumbers() {
        assertEquals(1, Version.compare("1.10", "1.9"));
        assertEquals(-1, Version.compare("1.2.3", "1.2.4"));
        assertEquals(0, Version.compare("1.2.3", "1.2.3"));
        assertEquals(1, Version.compare("20261213.164100", "20261213.093000"));
        assertEquals(-1, Version.compare("20261212.235959", "20261213.000001"));
    }

    @Test public void missingSegmentsCountAsZero() {
        assertEquals(0, Version.compare("1.0", "1"));
        assertEquals(0, Version.compare("2", "2.0.0"));
        assertEquals(1, Version.compare("1.0.1", "1"));
        assertEquals(-1, Version.compare("1", "1.0.1"));
    }

    @Test public void aReleaseBeatsItsPrerelease() {
        assertEquals(1, Version.compare("1.0", "1.0-beta"));
        assertEquals(-1, Version.compare("1.0-beta", "1.0"));
        assertEquals(-1, Version.compare("1.0-alpha", "1.0-beta"));
    }

    @Test public void hugeNumbersDoNotOverflow() {
        assertEquals(1, Version.compare("99999999999999999999999", "99999999999999999999998"));
    }

    @Test public void validity() {
        assertTrue(Version.valid("20261213.164100"));
        assertTrue(Version.valid("1.2.3-rc1"));
        assertFalse(Version.valid(""));
        assertFalse(Version.valid(null));
        assertFalse(Version.valid("-1"));
        assertFalse(Version.valid("1 2"));
        assertFalse(Version.valid("1;rm"));
        assertFalse(Version.valid("a".repeat(65)));
    }
}
