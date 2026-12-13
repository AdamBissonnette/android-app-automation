package com.aaa.daemon;

import android.os.Looper;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;

/** What scrcpy-server sets up before touching framework services from app_process. */
final class Workarounds {
    private Workarounds() {}

    static void apply() {
        try {
            Looper.prepareMainLooper();
        } catch (Throwable ignored) {
            // already prepared
        }
        try {
            Class<?> at = Class.forName("android.app.ActivityThread");
            Constructor<?> c = at.getDeclaredConstructor();
            c.setAccessible(true);
            Object thread = c.newInstance();
            Field current = at.getDeclaredField("sCurrentActivityThread");
            current.setAccessible(true);
            current.set(null, thread);
            Field system = at.getDeclaredField("mSystemThread");
            system.setAccessible(true);
            system.setBoolean(thread, true);
        } catch (Throwable t) {
            Main.log("workaround: no ActivityThread (" + t + ")");
        }
    }
}
