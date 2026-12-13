package com.aaa.daemon.core;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Reads the text of getevent: key events from "getevent -l" (or raw "getevent"), and devices from "getevent -lp". */
public final class GeteventParser {
    private GeteventParser() {}

    public enum Action { DOWN, UP, REPEAT }

    public static final class KeyEvent {
        public final String key; // KEY_VOLUMEDOWN, BTN_TOUCH, or 0x.. for a key with no name here
        public final Action action;

        KeyEvent(String key, Action action) {
            this.key = key;
            this.action = action;
        }

        public boolean isVolume() { return key.equals("KEY_VOLUMEDOWN") || key.equals("KEY_VOLUMEUP"); }

        public boolean isVolumeDown() { return key.equals("KEY_VOLUMEDOWN"); }

        @Override public String toString() { return key + " " + action; }
    }

    // /dev/input/event2: EV_KEY       KEY_VOLUMEDOWN       DOWN     (-l; also after a [ timestamp ] with -t)
    private static final Pattern LABELLED = Pattern.compile("\\bEV_KEY\\s+(\\w+)\\s+(DOWN|UP|REPEAT)\\s*$");
    // /dev/input/event2: 0001 0072 00000001                         (no -l)
    private static final Pattern RAW = Pattern.compile("(?:^|[\\s:\\]])0001\\s+([0-9a-fA-F]{4})\\s+([0-9a-fA-F]{8})\\s*$");
    private static final Pattern ADD_DEVICE = Pattern.compile("add device \\d+:\\s*(/dev/\\S+)");
    private static final Pattern NAME = Pattern.compile("^\\s*name:\\s*\"(.*)\"");

    /** The key event on this line, or null for anything else (touch axes, sync, device lines, errors). */
    public static KeyEvent parseKey(String line) {
        if (line == null) return null;
        Matcher m = LABELLED.matcher(line);
        if (m.find()) return new KeyEvent(m.group(1), Action.valueOf(m.group(2)));
        m = RAW.matcher(line);
        if (m.find()) {
            int code = Integer.parseInt(m.group(1), 16);
            long value = Long.parseLong(m.group(2), 16);
            Action a = value == 1 ? Action.DOWN : value == 0 ? Action.UP : value == 2 ? Action.REPEAT : null;
            if (a == null) return null;
            return new KeyEvent(code == 0x72 ? "KEY_VOLUMEDOWN" : code == 0x73 ? "KEY_VOLUMEUP" : String.format("0x%04x", code), a);
        }
        return null;
    }

    /** True for a Volume Down key going down. Releases and auto-repeat do not count. */
    public static boolean isVolumeDownPress(String line) {
        KeyEvent k = parseKey(line);
        return k != null && k.isVolumeDown() && k.action == Action.DOWN;
    }

    /** Devices in "getevent -lp" output that have KEY_VOLUMEDOWN: path -> name. */
    public static Map<String, String> volumeDevices(String lp) {
        Map<String, String> out = new LinkedHashMap<>();
        if (lp == null) return out;
        String dev = null, name = "";
        for (String line : lp.split("\\r?\\n")) {
            Matcher a = ADD_DEVICE.matcher(line);
            if (a.find()) {
                dev = a.group(1);
                name = "";
                continue;
            }
            Matcher n = NAME.matcher(line);
            if (n.find()) name = n.group(1);
            if (dev != null && line.contains("KEY_VOLUMEDOWN")) out.put(dev, name);
        }
        // names can come after the first key line on some builds; fill them in
        String d = null;
        for (String line : lp.split("\\r?\\n")) {
            Matcher a = ADD_DEVICE.matcher(line);
            if (a.find()) d = a.group(1);
            Matcher n = NAME.matcher(line);
            if (d != null && n.find() && out.containsKey(d)) out.put(d, n.group(1));
        }
        return out;
    }

    /** A line that says getevent could not read an input device. */
    public static boolean looksDenied(String line) {
        if (line == null) return false;
        String s = line.toLowerCase(java.util.Locale.US);
        return s.contains("permission denied") || s.contains("operation not permitted") || s.contains("avc:") || s.contains("could not open")
            || s.contains("could not get driver version") || s.contains("not found");
    }
}
