package com.aaa.daemon;

import android.os.SystemClock;
import android.view.InputDevice;
import android.view.InputEvent;
import android.view.MotionEvent;
import java.lang.reflect.Method;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Touches through InputManager.injectInputEvent, the call scrcpy-server and "input tap" both end in.
 * One finger at a time: a tap asked for while a press is still down is refused, never overlapped.
 * Down goes out delay seconds from now on a dedicated thread, up hold seconds after that.
 */
final class TouchInjector {
    private static final int INJECT_ASYNC = 0;
    private final Object manager;
    private final Method inject;
    private final AtomicBoolean down = new AtomicBoolean();
    private final ScheduledThreadPoolExecutor exec;

    TouchInjector() throws ReflectiveOperationException {
        Object m;
        try {
            m = Class.forName("android.hardware.input.InputManagerGlobal").getMethod("getInstance").invoke(null);
        } catch (ReflectiveOperationException e) {
            Method get = Class.forName("android.hardware.input.InputManager").getDeclaredMethod("getInstance");
            get.setAccessible(true);
            m = get.invoke(null);
        }
        manager = m;
        Method found = null;
        for (Class<?> c = m.getClass(); c != null && found == null; c = c.getSuperclass()) {
            try {
                found = c.getDeclaredMethod("injectInputEvent", InputEvent.class, int.class);
            } catch (NoSuchMethodException ignored) {
                // look in the parent
            }
        }
        if (found == null) throw new NoSuchMethodException("injectInputEvent(InputEvent, int)");
        found.setAccessible(true);
        inject = found;
        exec = new ScheduledThreadPoolExecutor(1, r -> {
            Thread t = new Thread(r, "aaa-touch");
            t.setPriority(Thread.MAX_PRIORITY);
            return t;
        });
    }

    boolean tap(int x, int y, double holdSeconds, double delaySeconds) {
        if (!down.compareAndSet(false, true)) return false;
        long delay = Math.max(0, (long) (delaySeconds * 1e9));
        long hold = Math.max(1_000_000L, (long) (holdSeconds * 1e9));
        final long[] downTime = new long[1];
        exec.schedule(() -> {
            downTime[0] = SystemClock.uptimeMillis();
            send(MotionEvent.ACTION_DOWN, x, y, downTime[0]);
        }, delay, TimeUnit.NANOSECONDS);
        exec.schedule(() -> {
            try {
                send(MotionEvent.ACTION_UP, x, y, downTime[0]);
            } finally {
                down.set(false);
            }
        }, delay + hold, TimeUnit.NANOSECONDS);
        return true;
    }

    private void send(int action, int x, int y, long downTime) {
        MotionEvent.PointerProperties[] props = {new MotionEvent.PointerProperties()};
        props[0].id = 0;
        props[0].toolType = MotionEvent.TOOL_TYPE_FINGER;
        MotionEvent.PointerCoords[] coords = {new MotionEvent.PointerCoords()};
        coords[0].x = x;
        coords[0].y = y;
        coords[0].pressure = action == MotionEvent.ACTION_UP ? 0f : 1f;
        coords[0].size = 1f;
        MotionEvent ev = MotionEvent.obtain(downTime, SystemClock.uptimeMillis(), action, 1, props, coords, 0, 0, 1f, 1f, 0, 0,
            InputDevice.SOURCE_TOUCHSCREEN, 0);
        try {
            inject.invoke(manager, ev, INJECT_ASYNC);
        } catch (ReflectiveOperationException e) {
            Main.log("touch: " + e.getCause());
        } finally {
            ev.recycle();
        }
    }
}
