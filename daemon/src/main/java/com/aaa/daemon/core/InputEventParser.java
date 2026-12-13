package com.aaa.daemon.core;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * Raw Linux struct input_event records, as read straight from /dev/input/eventN.
 * Little-endian. 64-bit kernel ABI: 24 bytes (8 tv_sec, 8 tv_usec, 2 type, 2 code, 4 value).
 * 32-bit: 16 bytes (4, 4, 2, 2, 4). Feeds complete records only; a partial tail is kept for the next read.
 */
public final class InputEventParser {
    public static final int EV_KEY = 1;
    public static final int KEY_VOLUMEDOWN = 114, KEY_VOLUMEUP = 115;

    private final int size, typeAt;
    private final byte[] buf;
    private int have;

    public InputEventParser(boolean bits64) {
        size = bits64 ? 24 : 16;
        typeAt = bits64 ? 16 : 8;
        buf = new byte[size];
    }

    /** True when this process is 64-bit (Pixel 9 Pro is arm64), from sun.arch.data.model, else os.arch. */
    public static boolean is64Bit() {
        String model = System.getProperty("sun.arch.data.model");
        if ("64".equals(model)) return true;
        if ("32".equals(model)) return false;
        String arch = System.getProperty("os.arch", "");
        return arch.contains("64");
    }

    public int recordSize() { return size; }

    public interface Sink {
        void record(int type, int code, int value);
    }

    /** Adds n bytes from data. Every complete record is handed to the sink, in order. */
    public void feed(byte[] data, int n, Sink sink) {
        int i = 0;
        while (i < n) {
            int take = Math.min(size - have, n - i);
            System.arraycopy(data, i, buf, have, take);
            have += take;
            i += take;
            if (have == size) {
                have = 0;
                ByteBuffer b = ByteBuffer.wrap(buf).order(ByteOrder.LITTLE_ENDIAN);
                int type = b.getShort(typeAt) & 0xffff;
                int code = b.getShort(typeAt + 2) & 0xffff;
                int value = b.getInt(typeAt + 4);
                sink.record(type, code, value);
            }
        }
    }

    /** The key event a record stands for, or null when it is not a key press, release or repeat. */
    public static GeteventParser.KeyEvent key(int type, int code, int value) {
        if (type != EV_KEY) return null;
        GeteventParser.Action a = value == 1 ? GeteventParser.Action.DOWN : value == 0 ? GeteventParser.Action.UP : value == 2 ? GeteventParser.Action.REPEAT : null;
        if (a == null) return null;
        String name = code == KEY_VOLUMEDOWN ? "KEY_VOLUMEDOWN" : code == KEY_VOLUMEUP ? "KEY_VOLUMEUP" : String.format("0x%04x", code);
        return new GeteventParser.KeyEvent(name, a);
    }
}
