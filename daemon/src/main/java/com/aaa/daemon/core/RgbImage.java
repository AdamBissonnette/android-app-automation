package com.aaa.daemon.core;

/** A picture held as 0xRRGGBB ints, row by row. Templates and test frames use it. */
public final class RgbImage implements Frame {
    public final int w;
    public final int h;
    public final int[] px;

    public RgbImage(int w, int h) {
        this(w, h, new int[w * h]);
    }

    public RgbImage(int w, int h, int[] px) {
        if (w <= 0 || h <= 0 || px.length < w * h) throw new IllegalArgumentException("bad image size");
        this.w = w;
        this.h = h;
        this.px = px;
    }

    /** Drops alpha, the way PIL's convert("RGB") does. */
    public static RgbImage fromArgb(int w, int h, int[] argb) {
        int[] p = new int[w * h];
        for (int i = 0; i < p.length; i++) p[i] = argb[i] & 0xFFFFFF;
        return new RgbImage(w, h, p);
    }

    @Override public int width() { return w; }

    @Override public int height() { return h; }

    @Override public int rgb(int x, int y) { return px[y * w + x]; }

    public void fill(int x1, int y1, int x2, int y2, int rgb) {
        for (int y = Math.max(0, y1); y < Math.min(h, y2); y++) {
            for (int x = Math.max(0, x1); x < Math.min(w, x2); x++) px[y * w + x] = rgb;
        }
    }
}
