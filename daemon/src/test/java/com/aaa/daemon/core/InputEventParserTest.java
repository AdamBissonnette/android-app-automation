package com.aaa.daemon.core;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.List;
import org.junit.Test;

public class InputEventParserTest {
    /** One little-endian struct input_event. */
    static byte[] rec(boolean bits64, int type, int code, int value) {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        int t = bits64 ? 8 : 4;
        for (int i = 0; i < 2 * t; i++) o.write(i == 0 ? 0x11 : 0); // timestamps, ignored
        o.write(type & 0xff); o.write((type >> 8) & 0xff);
        o.write(code & 0xff); o.write((code >> 8) & 0xff);
        o.write(value & 0xff); o.write((value >> 8) & 0xff); o.write((value >> 16) & 0xff); o.write((value >> 24) & 0xff);
        return o.toByteArray();
    }

    static List<String> decode(boolean bits64, byte[] all, int chunk) {
        InputEventParser p = new InputEventParser(bits64);
        List<String> out = new ArrayList<>();
        for (int i = 0; i < all.length; i += chunk) {
            int n = Math.min(chunk, all.length - i);
            byte[] part = new byte[n];
            System.arraycopy(all, i, part, 0, n);
            p.feed(part, n, (type, code, value) -> {
                GeteventParser.KeyEvent k = InputEventParser.key(type, code, value);
                out.add(k == null ? "ignored(" + type + ")" : k.toString());
            });
        }
        return out;
    }

    static byte[] join(byte[]... parts) {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        for (byte[] p : parts) o.write(p, 0, p.length);
        return o.toByteArray();
    }

    @Test public void recordSizes() {
        assertEquals(24, new InputEventParser(true).recordSize());
        assertEquals(16, new InputEventParser(false).recordSize());
    }

    @Test public void macJvmIs64Bit() {
        assertTrue(InputEventParser.is64Bit());
    }

    @Test public void volumeDownDownUpRepeat64() {
        byte[] all = join(rec(true, 1, 114, 1), rec(true, 0, 0, 0), rec(true, 1, 114, 0), rec(true, 1, 114, 2));
        assertEquals(List.of("KEY_VOLUMEDOWN DOWN", "ignored(0)", "KEY_VOLUMEDOWN UP", "KEY_VOLUMEDOWN REPEAT"), decode(true, all, all.length));
    }

    @Test public void volumeDownDownUpRepeat32() {
        byte[] all = join(rec(false, 1, 114, 1), rec(false, 1, 114, 0), rec(false, 1, 114, 2));
        assertEquals(List.of("KEY_VOLUMEDOWN DOWN", "KEY_VOLUMEDOWN UP", "KEY_VOLUMEDOWN REPEAT"), decode(false, all, all.length));
    }

    @Test public void partialReadsOneByteAtATime() {
        for (boolean b : new boolean[] {true, false}) {
            byte[] all = join(rec(b, 1, 114, 1), rec(b, 3, 53, 400), rec(b, 1, 114, 0), rec(b, 1, 115, 1));
            assertEquals("bits64=" + b, List.of("KEY_VOLUMEDOWN DOWN", "ignored(3)", "KEY_VOLUMEDOWN UP", "KEY_VOLUMEUP DOWN"), decode(b, all, 1));
            assertEquals("bits64=" + b, List.of("KEY_VOLUMEDOWN DOWN", "ignored(3)", "KEY_VOLUMEDOWN UP", "KEY_VOLUMEUP DOWN"), decode(b, all, 7));
        }
    }

    @Test public void aPartialTailIsKeptNotMisread() {
        InputEventParser p = new InputEventParser(true);
        List<String> out = new ArrayList<>();
        byte[] r = rec(true, 1, 114, 1);
        p.feed(r, 23, (t, c, v) -> out.add("x"));
        assertTrue("23 of 24 bytes is not a record yet", out.isEmpty());
        p.feed(new byte[] {r[23]}, 1, (t, c, v) -> out.add(InputEventParser.key(t, c, v).toString()));
        assertEquals(List.of("KEY_VOLUMEDOWN DOWN"), out);
    }

    @Test public void volumeUpAndOtherKeys() {
        GeteventParser.KeyEvent up = InputEventParser.key(1, 115, 1);
        assertTrue(up.isVolume());
        assertFalse(up.isVolumeDown());
        assertEquals("KEY_VOLUMEUP", up.key);
        assertEquals("0x0074", InputEventParser.key(1, 116, 1).key); // KEY_POWER
        assertEquals("0x014a", InputEventParser.key(1, 0x14a, 1).key); // BTN_TOUCH, code above 255
        assertFalse(InputEventParser.key(1, 0x14a, 1).isVolume());
    }

    @Test public void nonKeyEventsAndOddValuesIgnored() {
        assertNull(InputEventParser.key(0, 0, 0)); // EV_SYN
        assertNull(InputEventParser.key(3, 53, 400)); // EV_ABS
        assertNull(InputEventParser.key(4, 4, 1)); // EV_MSC
        assertNull(InputEventParser.key(1, 114, 3)); // unknown value
        assertNull(InputEventParser.key(1, 114, -1));
    }

    @Test public void highBitsOfCodeAndTypeAreUnsigned() {
        // type 0x0001, code 0x014a must not be read as negative
        byte[] r = rec(true, 1, 0x14a, 1);
        List<Integer> codes = new ArrayList<>();
        new InputEventParser(true).feed(r, r.length, (t, c, v) -> { codes.add(t); codes.add(c); codes.add(v); });
        assertEquals(List.of(1, 0x14a, 1), codes);
    }
}
