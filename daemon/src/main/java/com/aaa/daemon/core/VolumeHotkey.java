package com.aaa.daemon.core;

/**
 * N quick presses of one key run an action. Counts presses only (never releases or repeats; the caller passes
 * those out). A press closer than debounceMs to the last counted one is contact bounce and is ignored. After the
 * action fires, presses are ignored for cooldownMs so an extra press cannot undo it.
 */
public final class VolumeHotkey {
    public static final int PRESSES = 3;
    public static final long WINDOW_MS = 1200, DEBOUNCE_MS = 40, COOLDOWN_MS = 800;

    private final int presses;
    private final long windowMs, debounceMs, cooldownMs;
    private final Runnable action;
    private final long[] times;
    private int n;
    private long lastCounted = Long.MIN_VALUE / 2, quietUntil = Long.MIN_VALUE / 2;

    public VolumeHotkey(Runnable action) {
        this(PRESSES, WINDOW_MS, DEBOUNCE_MS, COOLDOWN_MS, action);
    }

    public VolumeHotkey(int presses, long windowMs, long debounceMs, long cooldownMs, Runnable action) {
        if (presses < 1) throw new IllegalArgumentException("presses must be at least 1");
        this.presses = presses;
        this.windowMs = windowMs;
        this.debounceMs = debounceMs;
        this.cooldownMs = cooldownMs;
        this.action = action;
        this.times = new long[presses];
    }

    /** One key-down at nowMs (any steady millisecond clock). True when it was the press that ran the action. */
    public synchronized boolean onDown(long nowMs) {
        if (nowMs < quietUntil) return false;
        if (nowMs - lastCounted < debounceMs) return false;
        lastCounted = nowMs;
        int k = 0;
        for (int i = 0; i < n; i++) if (nowMs - times[i] <= windowMs) times[k++] = times[i];
        n = k;
        times[n++] = nowMs;
        if (n < presses) return false;
        n = 0;
        quietUntil = nowMs + cooldownMs;
        action.run();
        return true;
    }

    public synchronized void reset() {
        n = 0;
    }
}
