package com.aaa.daemon.core;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import org.junit.Test;

public class ControlTest {
    @Test public void noAppMeansRunning() {
        Control c = new Control("f", null, () -> 0.06);
        assertEquals(Control.State.RUNNING, c.state());
        assertTrue(c.active());
        c.observe("com.anything", true);
        assertEquals(Control.State.RUNNING, c.state());
    }

    @Test public void waitsForTheAppThenResumes() {
        Control c = new Control("f", "com.game", () -> 0.06);
        assertEquals("not trusted until seen", Control.State.WAITING_FOR_APP, c.state());
        c.observe("com.game", true);
        assertEquals(Control.State.RUNNING, c.state());
        c.observe("com.android.launcher3", true);
        assertEquals(Control.State.WAITING_FOR_APP, c.state());
        assertFalse(c.active());
        c.observe(null, true); // unreadable keeps the last answer
        assertEquals(Control.State.WAITING_FOR_APP, c.state());
        c.observe("com.game", true);
        assertEquals(Control.State.RUNNING, c.state());
    }

    @Test public void screenOffPausesAndWakeResumes() {
        Control c = new Control("f", "com.game", null);
        c.observe("com.game", true);
        c.observe(null, false);
        assertEquals(Control.State.SCREEN_OFF, c.state());
        c.observe("com.game", true);
        assertEquals(Control.State.RUNNING, c.state());
    }

    @Test public void screenOffWithNoAppStillPauses() {
        Control c = new Control("f", "  ", null);
        assertNull(c.app());
        c.observe(null, false);
        assertEquals(Control.State.SCREEN_OFF, c.state());
    }

    @Test public void manualPauseAlwaysWins() {
        Control c = new Control("f", "com.game", null);
        c.observe("com.game", true);
        c.pause();
        assertEquals(Control.State.PAUSED, c.state());
        c.observe("com.other", true);
        assertEquals("still PAUSED, not WAITING", Control.State.PAUSED, c.state());
        c.observe("com.game", true);
        assertEquals("the app coming back does not undo a manual pause", Control.State.PAUSED, c.state());
        c.observe(null, false);
        assertEquals(Control.State.PAUSED, c.state());
        c.resume();
        assertEquals("screen is off, so not running yet", Control.State.SCREEN_OFF, c.state());
        c.observe("com.game", true);
        assertEquals(Control.State.RUNNING, c.state());
    }

    @Test public void resumeIntoWrongAppWaits() {
        Control c = new Control("f", "com.game", null);
        c.observe("com.other", true);
        c.pause();
        assertEquals(Control.State.WAITING_FOR_APP, c.resume());
    }

    @Test public void toggleFlips() {
        Control c = new Control("f", null, null);
        assertEquals(Control.State.PAUSED, c.toggle());
        assertEquals(Control.State.RUNNING, c.toggle());
    }

    @Test public void stopIsFinalAndRunsOnce() {
        Control c = new Control("f", null, null);
        int[] stops = {0};
        c.onStop(() -> stops[0]++);
        assertEquals(Control.State.STOPPING, c.stop());
        c.stop();
        c.resume();
        assertEquals(1, stops[0]);
        assertEquals(Control.State.STOPPING, c.state());
        assertFalse(c.active());
    }

    @Test public void listenerSeesOnlyChanges() {
        Control c = new Control("f", "com.game", null);
        List<Control.State> seen = new ArrayList<>();
        c.listen((s, ctl) -> seen.add(s));
        c.observe("com.game", true);
        c.observe("com.game", true);
        c.pause();
        c.pause();
        c.resume();
        assertEquals(Arrays.asList(Control.State.RUNNING, Control.State.PAUSED, Control.State.RUNNING), seen);
    }

    @Test public void changingTheConfiguredAppWaitsForTheNewOne() {
        Control c = new Control("f", "com.a", null);
        c.observe("com.a", true);
        c.setApp("com.b");
        assertEquals(Control.State.WAITING_FOR_APP, c.state());
        c.observe("com.b", true);
        assertEquals(Control.State.RUNNING, c.state());
        c.setApp(null);
        assertEquals(Control.State.RUNNING, c.state());
    }

    @Test public void statusMap() {
        Control c = new Control("f", "com.game", () -> 0.0612345);
        c.observe("com.game", true);
        Map<String, Object> s = c.status("http://127.0.0.1:8765/");
        assertEquals("RUNNING", s.get("state"));
        assertEquals("f", s.get("mode"));
        assertEquals("com.game", s.get("app"));
        assertEquals(0.0612, (Double) s.get("timing"), 1e-9);
        assertEquals(Boolean.FALSE, s.get("manualPaused"));
        assertNull(new Control("f", null, () -> Double.NaN).status("u").get("timing"));
    }
}
