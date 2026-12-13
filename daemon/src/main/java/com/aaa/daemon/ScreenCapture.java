package com.aaa.daemon;

import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.Image;
import android.media.ImageReader;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.Process;
import android.view.Surface;
import com.aaa.daemon.core.CaptureSupervisor;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Mirrors the default display into an RGBA ImageReader the way scrcpy-server does for the shell user:
 * DisplayManager.createVirtualDisplay(name, w, h, displayIdToMirror, surface) (hidden, Android 12+), else a
 * SurfaceControl display with the layer stack of display 0. No encoder, no decoder, no MediaProjection prompt.
 * open() and close() can be repeated on a new instance; close() releases the display so nothing is composited.
 */
final class ScreenCapture implements CaptureSupervisor.Capture {
    interface Consumer {
        /** Asked before each frame is looked at. false drops it unread (the image is still released). */
        default boolean wants(long arrivalNanos) { return true; }

        void onFrame(BufferFrame frame, long arrivalNanos);
    }

    private final int w, h;
    private final Consumer consumer;
    private final BufferFrame frame = new BufferFrame();
    private HandlerThread thread;
    private ImageReader reader;
    private VirtualDisplay virtualDisplay;
    private IBinder display;
    private boolean closed;
    String method = "none";

    ScreenCapture(int w, int h, Consumer consumer) {
        this.w = w;
        this.h = h;
        this.consumer = consumer;
    }

    @Override public void open() throws Exception {
        thread = new HandlerThread("aaa-capture", Process.THREAD_PRIORITY_URGENT_DISPLAY);
        thread.start();
        Handler handler = new Handler(thread.getLooper());
        reader = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 2);
        reader.setOnImageAvailableListener(r -> {
            long arrival = System.nanoTime();
            boolean want = consumer.wants(arrival);
            Image img;
            try {
                img = r.acquireLatestImage();
            } catch (RuntimeException e) {
                return; // closing
            }
            if (img == null) return;
            try {
                if (!want) return;
                Image.Plane p = img.getPlanes()[0];
                frame.set(p.getBuffer(), p.getRowStride(), p.getPixelStride(), w, h);
                consumer.onFrame(frame, arrival);
            } catch (Throwable t) {
                Main.log("frame: " + t);
            } finally {
                img.close();
            }
        }, handler);
        Surface surface = reader.getSurface();
        try {
            Method m = DisplayManager.class.getMethod("createVirtualDisplay", String.class, int.class, int.class, int.class, Surface.class);
            virtualDisplay = (VirtualDisplay) m.invoke(null, "aaa-daemon", w, h, 0, surface);
            method = "DisplayManager.createVirtualDisplay";
        } catch (Throwable dmError) {
            try {
                display = surfaceControlDisplay(surface);
                method = "SurfaceControl.createDisplay";
            } catch (Throwable scError) {
                Main.log("capture: DisplayManager failed: " + root(dmError));
                close();
                throw new Exception("Could not mirror the screen: " + root(scError), scError);
            }
        }
    }

    private IBinder surfaceControlDisplay(Surface surface) throws Exception {
        Class<?> sc = Class.forName("android.view.SurfaceControl");
        boolean secure = Build.VERSION.SDK_INT < 30 || (Build.VERSION.SDK_INT == 30 && !"S".equals(Build.VERSION.CODENAME));
        IBinder token = (IBinder) sc.getMethod("createDisplay", String.class, boolean.class).invoke(null, "aaa-daemon", secure);
        sc.getMethod("openTransaction").invoke(null);
        try {
            sc.getMethod("setDisplaySurface", IBinder.class, Surface.class).invoke(null, token, surface);
            Rect rect = new Rect(0, 0, w, h);
            sc.getMethod("setDisplayProjection", IBinder.class, int.class, Rect.class, Rect.class).invoke(null, token, 0, rect, rect);
            sc.getMethod("setDisplayLayerStack", IBinder.class, int.class).invoke(null, token, 0);
        } finally {
            sc.getMethod("closeTransaction").invoke(null);
        }
        return token;
    }

    /** Releases the display first (so no more frames are composed), then the reader and its thread. Safe to call twice. */
    @Override public synchronized void close() {
        if (closed) return;
        closed = true;
        try {
            if (virtualDisplay != null) virtualDisplay.release();
            if (display != null) Class.forName("android.view.SurfaceControl").getMethod("destroyDisplay", IBinder.class).invoke(null, display);
        } catch (Throwable ignored) {
            // the display may already be gone
        }
        virtualDisplay = null;
        display = null;
        if (reader != null) reader.setOnImageAvailableListener(null, null);
        if (thread != null) {
            thread.quitSafely();
            try {
                thread.join(1000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        if (reader != null) {
            try {
                reader.close();
            } catch (RuntimeException ignored) {
                // already closed
            }
        }
        reader = null;
        thread = null;
    }

    private static String root(Throwable t) {
        while (t.getCause() != null) t = t.getCause();
        return t.toString();
    }

    /** {width, height} of display 0 from DisplayManagerGlobal, else from wm size. */
    static int[] displaySize() {
        try {
            Class<?> g = Class.forName("android.hardware.display.DisplayManagerGlobal");
            Object inst = g.getMethod("getInstance").invoke(null);
            Object info = g.getMethod("getDisplayInfo", int.class).invoke(inst, 0);
            Field lw = info.getClass().getField("logicalWidth"), lh = info.getClass().getField("logicalHeight");
            return new int[] {lw.getInt(info), lh.getInt(info)};
        } catch (Throwable t) {
            Main.log("display: DisplayManagerGlobal failed (" + t + "), trying wm size");
        }
        try {
            java.lang.Process p = Runtime.getRuntime().exec(new String[] {"wm", "size"});
            BufferedReader in = new BufferedReader(new InputStreamReader(p.getInputStream()));
            int[] size = null;
            String line;
            Pattern pat = Pattern.compile("(\\d+)x(\\d+)");
            while ((line = in.readLine()) != null) {
                Matcher m = pat.matcher(line);
                if (m.find()) size = new int[] {Integer.parseInt(m.group(1)), Integer.parseInt(m.group(2))};
            }
            if (size != null) return size;
        } catch (Throwable t) {
            Main.log("display: wm size failed (" + t + ")");
        }
        throw new IllegalStateException("Could not read the screen size. Pass --size WxH.");
    }
}
