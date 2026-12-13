package com.aaa.daemon.core;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.util.Map;
import org.junit.Test;

public class GeteventParserTest {
    @Test public void labelledDownAndUp() {
        assertTrue(GeteventParser.isVolumeDownPress("/dev/input/event2: EV_KEY       KEY_VOLUMEDOWN       DOWN"));
        assertTrue(GeteventParser.isVolumeDownPress("EV_KEY       KEY_VOLUMEDOWN       DOWN                "));
        assertFalse(GeteventParser.isVolumeDownPress("/dev/input/event2: EV_KEY       KEY_VOLUMEDOWN       UP"));
        assertFalse(GeteventParser.isVolumeDownPress("/dev/input/event2: EV_KEY       KEY_VOLUMEDOWN       REPEAT"));
        assertEquals(GeteventParser.Action.UP, GeteventParser.parseKey("/dev/input/event2: EV_KEY KEY_VOLUMEDOWN UP").action);
    }

    @Test public void timestampedLines() {
        assertTrue(GeteventParser.isVolumeDownPress("[   40371.894573] /dev/input/event2: EV_KEY       KEY_VOLUMEDOWN       DOWN"));
        assertFalse(GeteventParser.isVolumeDownPress("[   40371.994573] /dev/input/event2: EV_KEY       KEY_VOLUMEDOWN       UP"));
        assertTrue(GeteventParser.isVolumeDownPress("[ 40371.894573] /dev/input/event2: 0001 0072 00000001"));
    }

    @Test public void volumeUpIsNotVolumeDown() {
        GeteventParser.KeyEvent k = GeteventParser.parseKey("/dev/input/event2: EV_KEY       KEY_VOLUMEUP         DOWN");
        assertTrue(k.isVolume());
        assertFalse(k.isVolumeDown());
        assertFalse(GeteventParser.isVolumeDownPress("/dev/input/event2: EV_KEY       KEY_VOLUMEUP         DOWN"));
        assertFalse(GeteventParser.isVolumeDownPress("/dev/input/event2: 0001 0073 00000001"));
    }

    @Test public void rawKeycode0072Value1() {
        assertTrue(GeteventParser.isVolumeDownPress("/dev/input/event2: 0001 0072 00000001"));
        assertTrue(GeteventParser.isVolumeDownPress("0001 0072 00000001"));
        assertFalse(GeteventParser.isVolumeDownPress("/dev/input/event2: 0001 0072 00000000"));
        assertFalse(GeteventParser.isVolumeDownPress("/dev/input/event2: 0001 0072 00000002"));
    }

    @Test public void touchAndSyncAndOtherKeysAreNotKeys() {
        assertNull(GeteventParser.parseKey("/dev/input/event3: EV_ABS       ABS_MT_POSITION_X    000001a4"));
        assertNull(GeteventParser.parseKey("/dev/input/event3: EV_ABS       ABS_MT_TRACKING_ID   00000f31"));
        assertNull(GeteventParser.parseKey("/dev/input/event3: EV_SYN       SYN_REPORT           00000000"));
        assertNull(GeteventParser.parseKey("/dev/input/event3: 0003 0035 000001a4"));
        assertNull(GeteventParser.parseKey("/dev/input/event3: 0000 0000 00000000"));
        assertNull(GeteventParser.parseKey("add device 1: /dev/input/event2"));
        assertNull(GeteventParser.parseKey(""));
        assertNull(GeteventParser.parseKey(null));
        GeteventParser.KeyEvent touch = GeteventParser.parseKey("/dev/input/event3: EV_KEY       BTN_TOUCH            DOWN");
        assertEquals("BTN_TOUCH", touch.key);
        assertFalse(touch.isVolume());
        assertFalse(GeteventParser.isVolumeDownPress("/dev/input/event0: EV_KEY       KEY_POWER            DOWN"));
    }

    private static final String LP = "add device 1: /dev/input/event3\n"
        + "  name:     \"synaptics_dsx\"\n"
        + "  events:\n"
        + "    KEY (0001): BTN_TOUCH\n"
        + "    ABS (0003): ABS_MT_SLOT           : value 0, min 0, max 9, fuzz 0, flat 0, resolution 0\n"
        + "add device 2: /dev/input/event1\n"
        + "  name:     \"gpio-keys\"\n"
        + "  events:\n"
        + "    KEY (0001): KEY_VOLUMEDOWN        KEY_VOLUMEUP          KEY_POWER\n"
        + "add device 3: /dev/input/event0\n"
        + "  name:     \"qpnp_pon\"\n"
        + "  events:\n"
        + "    KEY (0001): KEY_POWER             KEY_VOLUMEDOWN\n";

    @Test public void findsDevicesWithAVolumeDownKey() {
        Map<String, String> d = GeteventParser.volumeDevices(LP);
        assertEquals(2, d.size());
        assertEquals("gpio-keys", d.get("/dev/input/event1"));
        assertEquals("qpnp_pon", d.get("/dev/input/event0"));
        assertTrue(GeteventParser.volumeDevices("add device 1: /dev/input/event3\n  name: \"x\"\n  KEY (0001): BTN_TOUCH\n").isEmpty());
        assertTrue(GeteventParser.volumeDevices(null).isEmpty());
    }

    @Test public void keyListContinuedOnLaterLinesStillBelongsToTheDevice() {
        String lp = "add device 1: /dev/input/event5\n  name:     \"Pixel Buttons\"\n  events:\n    KEY (0001): KEY_POWER\n                KEY_VOLUMEDOWN\n";
        assertEquals("Pixel Buttons", GeteventParser.volumeDevices(lp).get("/dev/input/event5"));
    }

    @Test public void deniedLines() {
        assertTrue(GeteventParser.looksDenied("could not get driver version for /dev/input/mouse0, Permission denied"));
        assertTrue(GeteventParser.looksDenied("could not open /dev/input/event0, Permission denied"));
        assertTrue(GeteventParser.looksDenied("type=1400 audit(0.0:99): avc: denied { read } for name=\"event1\""));
        assertFalse(GeteventParser.looksDenied("/dev/input/event2: EV_KEY       KEY_VOLUMEDOWN       DOWN"));
    }
}
