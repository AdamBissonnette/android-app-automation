package com.aaa.daemon.core;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Reads the foreground package and the screen state out of dumpsys text. The patterns are the ones AOSP prints on
 * Android 10 to 15 (the same ones aaa/device.py uses over adb), in order of how well they say what has the input focus.
 */
public final class ForegroundParser {
    private ForegroundParser() {}

    private static final Pattern[] FOREGROUND = {
        // dumpsys window: mCurrentFocus=Window{9a3f u0 com.pkg/com.pkg.Main}. The input target; null mid-transition.
        Pattern.compile("mCurrentFocus=Window\\{[0-9a-fA-F]+ u\\d+ ([^\\s}/]+)"),
        // dumpsys activity activities, Android 10+: topResumedActivity=ActivityRecord{9a3f u0 com.pkg/.Main t12}
        Pattern.compile("[tT]opResumedActivity[=:]\\s*ActivityRecord\\{[0-9a-fA-F]+ u\\d+ ([^\\s/}]+)/"),
        // mResumedActivity: ActivityRecord{...} (10, 11) and ResumedActivity: ActivityRecord{...} (12+)
        Pattern.compile("\\bm?ResumedActivity[=:]\\s*ActivityRecord\\{[0-9a-fA-F]+ u\\d+ ([^\\s/}]+)/"),
        // mFocusedApp=ActivityRecord{...} (12+) or mFocusedApp=Token{.. ActivityRecord{...}} (10, 11)
        Pattern.compile("mFocusedApp=[^\\n]*?ActivityRecord\\{[0-9a-fA-F]+ u\\d+ ([^\\s/}]+)/"),
    };
    private static final Pattern WAKEFULNESS = Pattern.compile("mWakefulness=(\\w+)");
    private static final Pattern DISPLAY_POWER = Pattern.compile("Display Power: state=(\\w+)");

    /** The package in front, or null when the text does not say. Pass window and activity dumps joined. */
    public static String foregroundPackage(String text) {
        if (text == null) return null;
        for (Pattern p : FOREGROUND) {
            Matcher m = p.matcher(text);
            if (m.find()) return m.group(1);
        }
        return null;
    }

    /** true when the screen is on, false when it is off or dozing, null when the text does not say. */
    public static Boolean screenOn(String power) {
        if (power == null) return null;
        Boolean awake = null;
        Matcher w = WAKEFULNESS.matcher(power);
        if (w.find()) awake = w.group(1).equals("Awake") || w.group(1).equals("Dreaming");
        Matcher d = DISPLAY_POWER.matcher(power);
        if (d.find()) {
            String s = d.group(1);
            boolean on = s.equals("ON") || s.equals("ON_SUSPEND") || s.equals("VR");
            if (!on) return false;
            return awake == null ? Boolean.TRUE : awake;
        }
        return awake;
    }
}
