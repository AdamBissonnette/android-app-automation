package com.aaa.daemon.core;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class VolumeHotkeyTest {
    private int fired;
    private final VolumeHotkey hk = new VolumeHotkey(() -> fired++);

    @Test public void threePressesInTimeFire() {
        assertFalse(hk.onDown(1000));
        assertFalse(hk.onDown(1300));
        assertTrue(hk.onDown(1600));
        assertEquals(1, fired);
    }

    @Test public void exactlyTheWindowStillCounts() {
        hk.onDown(0);
        hk.onDown(600);
        assertTrue(hk.onDown(1200));
    }

    @Test public void twoPressesDoNothing() {
        hk.onDown(0);
        hk.onDown(300);
        assertEquals(0, fired);
        hk.onDown(5000);
        assertEquals("the third is too late for the first two", 0, fired);
    }

    @Test public void threeSpreadOverMoreThanTheWindowDoNotFire() {
        hk.onDown(0);
        hk.onDown(700);
        assertFalse(hk.onDown(1400));
        assertEquals(0, fired);
        assertFalse("0 has aged out; 700 1400 2000 spans 1300", hk.onDown(2000));
        assertTrue("1400 2000 2500 spans 1100", hk.onDown(2500));
    }

    @Test public void bounceIsNotAPress() {
        hk.onDown(0);
        hk.onDown(10); // contact bounce
        hk.onDown(25);
        assertFalse(hk.onDown(300));
        assertEquals("0 and 300 are two presses", 0, fired);
        assertTrue(hk.onDown(600));
    }

    @Test public void justOverTheDebounceCounts() {
        hk.onDown(0);
        hk.onDown(40);
        assertTrue(hk.onDown(80));
    }

    @Test public void cooldownStopsAFourthPressFromFlippingItBack() {
        hk.onDown(0);
        hk.onDown(200);
        assertTrue(hk.onDown(400));
        assertFalse(hk.onDown(500));
        assertFalse(hk.onDown(700));
        assertFalse(hk.onDown(1100));
        assertEquals(1, fired);
        // the ignored presses were not counted toward the next one
        assertFalse(hk.onDown(1250));
        assertFalse(hk.onDown(1500));
        assertTrue(hk.onDown(1800));
        assertEquals(2, fired);
    }

    @Test public void togglesControlBothWays() {
        Control c = new Control("f", null, null);
        VolumeHotkey h = new VolumeHotkey(c::toggle);
        assertEquals(Control.State.RUNNING, c.state());
        h.onDown(0); h.onDown(200); h.onDown(400);
        assertEquals(Control.State.PAUSED, c.state());
        h.onDown(5000); h.onDown(5200); h.onDown(5400);
        assertEquals(Control.State.RUNNING, c.state());
    }
}
