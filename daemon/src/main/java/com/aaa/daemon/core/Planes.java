package com.aaa.daemon.core;

import java.util.Arrays;

/**
 * A region of a frame copied out once, as packed RGB and three channel planes, with integral images for
 * template matching. Buffers are reused between frames, so a steady loop allocates nothing.
 */
public final class Planes {
    public int w;
    public int h;
    public int[] px = new int[0];
    private int[] r = new int[0], g = new int[0], b = new int[0];
    private long[] sr = new long[0], sg = sr, sb = sr, qr = sr, qg = sr, qb = sr;
    private boolean integrals;

    /** Copy [x1, x2) x [y1, y2). False, and empty, when the box is not inside the frame. */
    public boolean load(Frame f, int x1, int y1, int x2, int y2) {
        if (x1 < 0 || y1 < 0 || x2 > f.width() || y2 > f.height() || x2 <= x1 || y2 <= y1) {
            w = h = 0;
            return false;
        }
        size(x2 - x1, y2 - y1);
        int i = 0;
        for (int y = y1; y < y2; y++) {
            for (int x = x1; x < x2; x++) put(i++, f.rgb(x, y));
        }
        return true;
    }

    /** The whole frame shrunk by k, each pixel the rounded mean of a k x k block. */
    public void loadDownscaled(Frame f, int k) {
        loadDownscaledRegion(f, k, 0, 0, f.width() / k, f.height() / k);
    }

    /** cw x ch shrunken pixels, the first covering the k x k block that starts at pixel (rx, ry). */
    public void loadDownscaledRegion(Frame f, int k, int rx, int ry, int cw, int ch) {
        size(cw, ch);
        int n = k * k, half = n / 2, i = 0;
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                int rs = 0, gs = 0, bs = 0;
                for (int dy = 0; dy < k; dy++) {
                    for (int dx = 0; dx < k; dx++) {
                        int c = f.rgb(rx + x * k + dx, ry + y * k + dy);
                        rs += (c >> 16) & 255;
                        gs += (c >> 8) & 255;
                        bs += c & 255;
                    }
                }
                put(i++, (((rs + half) / n) << 16) | (((gs + half) / n) << 8) | ((bs + half) / n));
            }
        }
    }

    public static RgbImage downscale(RgbImage image, int k) {
        Planes p = new Planes();
        p.loadDownscaled(image, k);
        return new RgbImage(p.w, p.h, Arrays.copyOf(p.px, p.w * p.h));
    }

    private void size(int nw, int nh) {
        w = nw;
        h = nh;
        int n = nw * nh;
        if (px.length < n) {
            px = new int[n];
            r = new int[n];
            g = new int[n];
            b = new int[n];
        }
        integrals = false;
    }

    private void put(int i, int c) {
        px[i] = c;
        r[i] = (c >> 16) & 255;
        g[i] = (c >> 8) & 255;
        b[i] = c & 255;
    }

    private void integrate() {
        int W = w + 1, n = W * (h + 1);
        if (sr.length < n) {
            sr = new long[n]; sg = new long[n]; sb = new long[n];
            qr = new long[n]; qg = new long[n]; qb = new long[n];
        }
        for (int x = 0; x < W; x++) sr[x] = sg[x] = sb[x] = qr[x] = qg[x] = qb[x] = 0;
        for (int y = 1; y <= h; y++) {
            long ar = 0, ag = 0, ab = 0, br = 0, bg = 0, bb = 0;
            int row = y * W, up = row - W, src = (y - 1) * w;
            sr[row] = sg[row] = sb[row] = qr[row] = qg[row] = qb[row] = 0;
            for (int x = 1; x <= w; x++) {
                int k = src + x - 1;
                int cr = r[k], cg = g[k], cb = b[k];
                ar += cr; ag += cg; ab += cb;
                br += cr * cr; bg += cg * cg; bb += cb * cb;
                sr[row + x] = sr[up + x] + ar;
                sg[row + x] = sg[up + x] + ag;
                sb[row + x] = sb[up + x] + ab;
                qr[row + x] = qr[up + x] + br;
                qg[row + x] = qg[up + x] + bg;
                qb[row + x] = qb[up + x] + bb;
            }
        }
        integrals = true;
    }

    private static long rect(long[] s, int a, int b, int c, int d) {
        return s[d] - s[b] - s[c] + s[a];
    }

    /** cv2.TM_CCOEFF_NORMED for a 3-channel picture with the template's top-left at (ox, oy). */
    public double score(Template t, int ox, int oy) {
        if (t.flat) return 1.0;
        if (!integrals) integrate();
        double num = 0;
        int k = 0;
        for (int ty = 0; ty < t.h; ty++) {
            int row = (oy + ty) * w + ox;
            for (int tx = 0; tx < t.w; tx++, k++) {
                int i = row + tx;
                num += t.tr[k] * r[i] + t.tg[k] * g[i] + t.tb[k] * b[i];
            }
        }
        int W = w + 1;
        int a = oy * W + ox, bb = a + t.w, c = (oy + t.h) * W + ox, d = c + t.w;
        double n = t.n;
        double s;
        double wnd = 0;
        s = rect(sr, a, bb, c, d); wnd += rect(qr, a, bb, c, d) - s * s / n;
        s = rect(sg, a, bb, c, d); wnd += rect(qg, a, bb, c, d) - s * s / n;
        s = rect(sb, a, bb, c, d); wnd += rect(qb, a, bb, c, d) - s * s / n;
        double tt = Math.sqrt(Math.max(wnd, 0)) * t.norm;
        if (Math.abs(num) < tt) return num / tt;
        if (Math.abs(num) < tt * 1.125) return num > 0 ? 1 : -1;
        return 0;
    }

    /**
     * Like best() for a picture with one clear peak, in about a third of the work: every second position first,
     * then every position next to the best of those. The same scores, the same peak.
     */
    public double[] bestSparse(Template t, int x0, int y0, int x1, int y1) {
        x0 = Math.max(0, x0);
        y0 = Math.max(0, y0);
        x1 = Math.min(x1, w - t.w);
        y1 = Math.min(y1, h - t.h);
        double[] out = {-2, 0, 0};
        for (int y = y0; y <= y1; y += 2) {
            for (int x = x0; x <= x1; x += 2) {
                double s = score(t, x, y);
                if (s > out[0]) {
                    out[0] = s;
                    out[1] = x;
                    out[2] = y;
                }
            }
        }
        if (out[0] < -1) return out;
        int bx = (int) out[1], by = (int) out[2];
        for (int y = Math.max(y0, by - 1); y <= Math.min(y1, by + 1); y++) {
            for (int x = Math.max(x0, bx - 1); x <= Math.min(x1, bx + 1); x++) {
                if (x == bx && y == by) continue;
                double s = score(t, x, y);
                if (s > out[0]) {
                    out[0] = s;
                    out[1] = x;
                    out[2] = y;
                }
            }
        }
        return out;
    }

    /** {score, x, y} of the best top-left in [x0, x1] x [y0, y1], stopping early once a score reaches stopAt. */
    public double[] best(Template t, int x0, int y0, int x1, int y1, double stopAt) {
        x0 = Math.max(0, x0);
        y0 = Math.max(0, y0);
        x1 = Math.min(x1, w - t.w);
        y1 = Math.min(y1, h - t.h);
        double[] out = {-2, 0, 0};
        for (int y = y0; y <= y1; y++) {
            for (int x = x0; x <= x1; x++) {
                double s = score(t, x, y);
                if (s > out[0]) {
                    out[0] = s;
                    out[1] = x;
                    out[2] = y;
                    if (s >= stopAt) return out;
                }
            }
        }
        return out;
    }
}
