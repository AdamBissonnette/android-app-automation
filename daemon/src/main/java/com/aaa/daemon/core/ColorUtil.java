package com.aaa.daemon.core;

/** Colour helpers that give the same numbers as OpenCV's 8-bit COLOR_BGR2HSV (H 0-179, S and V 0-255). */
public final class ColorUtil {
    private ColorUtil() {}

    private static final int SHIFT = 12;
    private static final int[] SDIV = new int[256];
    private static final int[] HDIV = new int[256];

    static {
        for (int i = 1; i < 256; i++) {
            SDIV[i] = (int) Math.rint((255 << SHIFT) / (double) i);
            HDIV[i] = (int) Math.rint((180 << SHIFT) / (6.0 * i));
        }
    }

    /** HSV packed as h << 16 | s << 8 | v, with OpenCV's fixed-point rounding. */
    public static int hsv(int rgb) {
        int r = (rgb >> 16) & 255, g = (rgb >> 8) & 255, b = rgb & 255;
        int v = Math.max(r, Math.max(g, b));
        int diff = v - Math.min(r, Math.min(g, b));
        int s = (diff * SDIV[v] + (1 << (SHIFT - 1))) >> SHIFT;
        int h;
        if (v == r) h = g - b;
        else if (v == g) h = b - r + 2 * diff;
        else h = r - g + 4 * diff;
        h = (h * HDIV[diff] + (1 << (SHIFT - 1))) >> SHIFT;
        if (h < 0) h += 180;
        return (h << 16) | (s << 8) | v;
    }

    public static int[] hsvTriple(int rgb) {
        int p = hsv(rgb);
        return new int[] {(p >> 16) & 255, (p >> 8) & 255, p & 255};
    }

    /** 0xRRGGBB for #RRGGBB or RRGGBB, else -1. A file path never looks like this. */
    public static int hex(Object value) {
        if (!(value instanceof String)) return -1;
        String text = ((String) value).trim();
        if (text.startsWith("#")) text = text.substring(1);
        if (!text.matches("[0-9a-fA-F]{6}")) return -1;
        return Integer.parseInt(text, 16);
    }

    /** The zone.py _near test: hue within 12 (wrapping at 180), saturation and value within 90. */
    public static boolean near(int hsvPacked, int[] target) {
        int dh = Math.abs(((hsvPacked >> 16) & 255) - target[0]);
        dh = Math.min(dh, 180 - dh);
        return dh <= 12
            && Math.abs(((hsvPacked >> 8) & 255) - target[1]) <= 90
            && Math.abs((hsvPacked & 255) - target[2]) <= 90;
    }

    /** RGB Euclidean distance within tolerance, given as tolerance squared. */
    public static boolean within(int rgb, int target, double tolerance2) {
        int dr = ((rgb >> 16) & 255) - ((target >> 16) & 255);
        int dg = ((rgb >> 8) & 255) - ((target >> 8) & 255);
        int db = (rgb & 255) - (target & 255);
        return dr * dr + dg * dg + db * db <= tolerance2;
    }
}
