package com.aaa.daemon.core;

/** A template ready for TM_CCOEFF_NORMED: each channel minus its mean, and the norm of all three. */
public final class Template {
    public final RgbImage image;
    public final int w;
    public final int h;
    final int n;
    final float[] tr;
    final float[] tg;
    final float[] tb;
    final double norm;
    final boolean flat;

    public Template(RgbImage image) {
        this.image = image;
        w = image.w;
        h = image.h;
        n = w * h;
        double mr = 0, mg = 0, mb = 0;
        for (int i = 0; i < n; i++) {
            int c = image.px[i];
            mr += (c >> 16) & 255;
            mg += (c >> 8) & 255;
            mb += c & 255;
        }
        mr /= n;
        mg /= n;
        mb /= n;
        tr = new float[n];
        tg = new float[n];
        tb = new float[n];
        double s2 = 0;
        for (int i = 0; i < n; i++) {
            int c = image.px[i];
            double r = ((c >> 16) & 255) - mr, g = ((c >> 8) & 255) - mg, b = (c & 255) - mb;
            tr[i] = (float) r;
            tg[i] = (float) g;
            tb[i] = (float) b;
            s2 += r * r + g * g + b * b;
        }
        norm = Math.sqrt(s2);
        flat = s2 / n < 2.220446049250313E-16;
    }
}
