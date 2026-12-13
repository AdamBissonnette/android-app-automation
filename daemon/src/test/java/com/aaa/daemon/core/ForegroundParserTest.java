package com.aaa.daemon.core;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

import org.junit.Test;

/** Lines in the formats AOSP prints for each release (as aaa/device.py reads them over adb). */
public class ForegroundParserTest {
    private static final String PKG = "com.example.game";

    @Test public void android10Window() {
        String t = "  mCurrentFocus=Window{3f2a1c u0 com.example.game/com.example.game.MainActivity}\n"
            + "  mFocusedApp=Token{8d1e QQQ ActivityRecord{1b2c3 u0 com.example.game/.MainActivity t42}}\n";
        assertEquals(PKG, ForegroundParser.foregroundPackage(t));
    }

    @Test public void android10FocusedAppOnly() {
        assertEquals(PKG, ForegroundParser.foregroundPackage("  mCurrentFocus=null\n  mFocusedApp=Token{8d1e ActivityRecord{1b2c3 u0 com.example.game/.MainActivity t42}}\n"));
    }

    @Test public void android11ResumedActivity() {
        String t = "  mCurrentFocus=null\n  mResumedActivity: ActivityRecord{c0ffee u0 com.example.game/.MainActivity t7}\n";
        assertEquals(PKG, ForegroundParser.foregroundPackage(t));
    }

    @Test public void android12TopResumed() {
        String t = "  mCurrentFocus=null\n  topResumedActivity=ActivityRecord{12ab34 u0 com.example.game/.MainActivity t9 f}}\n"
            + "  ResumedActivity: ActivityRecord{12ab34 u0 com.example.game/.MainActivity t9 f}\n";
        assertEquals(PKG, ForegroundParser.foregroundPackage(t));
    }

    @Test public void android13WindowFocusWithSuffix() {
        assertEquals(PKG, ForegroundParser.foregroundPackage("  mCurrentFocus=Window{9f8e7d u0 com.example.game/com.unity3d.player.UnityPlayerActivity}\n"));
    }

    @Test public void android14ActivityOnly() {
        String t = "  ResumedActivity: ActivityRecord{77aa u0 com.example.game/.MainActivity t31}\n";
        assertEquals(PKG, ForegroundParser.foregroundPackage(t));
        t = "  topResumedActivity=ActivityRecord{77aa u10 com.example.game/.MainActivity t31}\n";
        assertEquals(PKG, ForegroundParser.foregroundPackage(t));
    }

    @Test public void android15FocusedApp() {
        assertEquals(PKG, ForegroundParser.foregroundPackage("  mCurrentFocus=null\n  mFocusedApp=ActivityRecord{5d6e7f u0 com.example.game/.MainActivity t55}\n"));
    }

    @Test public void systemWindowInFrontIsNotTheApp() {
        String t = "  mCurrentFocus=Window{aa11 u0 NotificationShade}\n  mFocusedApp=ActivityRecord{5d6e7f u0 com.example.game/.MainActivity t55}\n";
        assertEquals("NotificationShade", ForegroundParser.foregroundPackage(t));
        assertEquals("com.android.launcher3", ForegroundParser.foregroundPackage("mCurrentFocus=Window{1 u0 com.android.launcher3/com.android.launcher3.Launcher}"));
    }

    @Test public void topResumedBeatsPlainResumedWhenFocusIsNull() {
        String t = "  mCurrentFocus=null\n  ResumedActivity: ActivityRecord{1 u0 com.other/.A t1}\n  topResumedActivity=ActivityRecord{2 u0 com.example.game/.B t2}\n";
        assertEquals(PKG, ForegroundParser.foregroundPackage(t));
    }

    @Test public void unknownIsNull() {
        assertNull(ForegroundParser.foregroundPackage("  mCurrentFocus=null\n"));
        assertNull(ForegroundParser.foregroundPackage(""));
        assertNull(ForegroundParser.foregroundPackage(null));
    }

    @Test public void screenState() {
        assertEquals(Boolean.TRUE, ForegroundParser.screenOn("mWakefulness=Awake\nDisplay Power: state=ON\n"));
        assertEquals(Boolean.FALSE, ForegroundParser.screenOn("mWakefulness=Asleep\nDisplay Power: state=OFF\n"));
        assertEquals(Boolean.FALSE, ForegroundParser.screenOn("mWakefulness=Dozing\n"));
        assertEquals(Boolean.FALSE, ForegroundParser.screenOn("mWakefulness=Awake\nDisplay Power: state=OFF\n"));
        assertEquals(Boolean.FALSE, ForegroundParser.screenOn("Display Power: state=DOZE\n"));
        assertEquals(Boolean.TRUE, ForegroundParser.screenOn("Display Power: state=ON\n"));
        assertEquals(Boolean.TRUE, ForegroundParser.screenOn("mWakefulness=Dreaming\n"));
        assertNull(ForegroundParser.screenOn(""));
    }
}
