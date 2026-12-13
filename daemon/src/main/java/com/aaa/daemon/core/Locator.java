package com.aaa.daemon.core;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/**
 * Finds a button picture on the screen, like aaa/match.py locate_bgr, with the same TM_CCOEFF_NORMED scores.
 * A search runs on a shrunken copy first and checks the best three places at full size. To keep it cheap:
 * a searchBox limits it to one region; otherwise it looks in a window around where the picture was last found
 * (or where its tap point is) first, and scans the whole screen only when that window has no match.
 */
public final class Locator {
    public static final class Match {
        public final double score;
        public final int x;
        public final int y;

        Match(double score, int x, int y) {
            this.score = score;
            this.x = x;
            this.y = y;
        }
    }

    public static final class Target {
        public final Template full;
        final Template coarse;
        final int factor;
        int lastX = -1, lastY = -1; // top-left of the last match

        Target(Template full, Template coarse, int factor) {
            this.full = full;
            this.coarse = coarse;
            this.factor = factor;
        }

        public void forgetHint() {
            lastX = lastY = -1;
        }
    }

    /** How far the coarse score may sit under the minimum and still be checked at full size. */
    static final double COARSE_SLACK = 0.35;
    /** A full-size score this high ends the search; no other place can be a better answer for a button. */
    static final double SURE = 0.98;

    public static Target prepare(RgbImage image) {
        int factor = 1;
        for (int k : new int[] {8, 4, 2}) {
            if (image.w / k >= 8 && image.h / k >= 5) {
                factor = k;
                break;
            }
        }
        Template full = new Template(image);
        return new Target(full, factor == 1 ? full : new Template(Planes.downscale(image, factor)), factor);
    }

    private Frame frame;
    private final Map<Integer, Planes> coarse = new HashMap<>();
    private final Set<Integer> loaded = new HashSet<>();
    private final Planes part = new Planes();
    private final Planes fine = new Planes();
    private int localWindow = 160;
    /** Searches answered inside the local window, searches that needed the whole screen, and searches limited by a box. */
    public int localHits, localMisses, fullScans, boxScans;

    /** Pixels either side of the last place a picture was found that are tried first. 0 turns it off. */
    public void setLocalWindow(int px) { localWindow = Math.max(0, px); }

    /** Searches after this use this frame. Shrunken copies of the whole frame are made once, and only if needed. */
    public void begin(Frame f) {
        frame = f;
        loaded.clear();
    }

    public Match find(Target t, double minimum) {
        return find(t, minimum, null, -1, -1);
    }

    /**
     * box is {x1, y1, x2, y2} that the picture must lie inside (null for anywhere). hintX, hintY is a point
     * on the picture, such as its tap point, used when it has not been found yet (-1 for none).
     */
    public Match find(Target t, double minimum, int[] box, int hintX, int hintY) {
        Frame f = frame;
        if (f == null || t == null) return null;
        int tw = t.full.w, th = t.full.h, W = f.width(), H = f.height();
        if (W < tw || H < th) return null;
        if (box != null) {
            boxScans++;
            return keep(t, minimum, region(t, f, minimum, box[0], box[1], box[2] - tw, box[3] - th));
        }
        int hx = -1, hy = -1;
        if (t.lastX >= 0) {
            hx = t.lastX;
            hy = t.lastY;
        } else if (hintX >= 0 && hintY >= 0) {
            hx = hintX - tw / 2;
            hy = hintY - th / 2;
        }
        if (hx >= 0 && localWindow > 0 && (2 * localWindow + tw < W || 2 * localWindow + th < H)) {
            Match m = region(t, f, minimum, hx - localWindow, hy - localWindow, hx + localWindow, hy + localWindow);
            if (m != null && m.score >= minimum) {
                localHits++;
                return keep(t, minimum, m);
            }
            localMisses++;
        }
        fullScans++;
        return keep(t, minimum, region(t, f, minimum, 0, 0, W - tw, H - th));
    }

    private static Match keep(Target t, double minimum, Match m) {
        if (m == null || m.score < minimum) return null;
        t.lastX = m.x - t.full.w / 2;
        t.lastY = m.y - t.full.h / 2;
        return m;
    }

    /** Best match with the top-left corner inside [x0, x1] x [y0, y1] (clamped to the frame). */
    private Match region(Target t, Frame f, double minimum, int x0, int y0, int x1, int y1) {
        int tw = t.full.w, th = t.full.h;
        x0 = Math.max(0, x0);
        y0 = Math.max(0, y0);
        x1 = Math.min(x1, f.width() - tw);
        y1 = Math.min(y1, f.height() - th);
        if (x1 < x0 || y1 < y0) return null;
        if (t.factor == 1) {
            if (!fine.load(f, x0, y0, x1 + tw, y1 + th)) return null;
            double[] b = fine.best(t.full, 0, 0, x1 - x0, y1 - y0, 2);
            return new Match(b[0], x0 + (int) b[1] + tw / 2, y0 + (int) b[2] + th / 2);
        }
        int k = t.factor, cw = t.coarse.w, ch = t.coarse.h;
        int cx0 = x0 / k, cy0 = y0 / k, cx1 = x1 / k, cy1 = y1 / k;
        Planes p;
        if (x0 == 0 && y0 == 0 && x1 == f.width() - tw && y1 == f.height() - th) {
            p = coarse.get(k);
            if (p == null) {
                p = new Planes();
                coarse.put(k, p);
            }
            if (loaded.add(k)) p.loadDownscaled(f, k);
            cx1 = p.w - cw;
            cy1 = p.h - ch;
        } else {
            p = part;
            p.loadDownscaledRegion(f, k, cx0 * k, cy0 * k, cx1 - cx0 + cw, cy1 - cy0 + ch);
        }
        double[] cs = {-3, -3, -3};
        int[] cx = new int[3], cy = new int[3];
        for (int y = 0; y <= cy1 - cy0; y++) {
            for (int x = 0; x <= cx1 - cx0; x++) {
                double s = p.score(t.coarse, x, y);
                if (s <= cs[2]) continue;
                int ax = cx0 + x, ay = cy0 + y;
                int near = -1;
                for (int j = 0; j < 3; j++) {
                    if (cs[j] > -3 && Math.abs(cx[j] - ax) <= 2 && Math.abs(cy[j] - ay) <= 2) {
                        near = j;
                        break;
                    }
                }
                int slot = near >= 0 ? near : 2;
                if (s <= cs[slot]) continue;
                cs[slot] = s;
                cx[slot] = ax;
                cy[slot] = ay;
                for (int j = slot; j > 0 && cs[j] > cs[j - 1]; j--) {
                    double ts = cs[j]; cs[j] = cs[j - 1]; cs[j - 1] = ts;
                    int tx = cx[j]; cx[j] = cx[j - 1]; cx[j - 1] = tx;
                    int ty = cy[j]; cy[j] = cy[j - 1]; cy[j - 1] = ty;
                }
            }
        }
        Match best = null;
        for (int j = 0; j < 3; j++) {
            if (cs[j] < minimum - COARSE_SLACK) continue;
            int fx0 = Math.max(x0, cx[j] * k - k - 2), fy0 = Math.max(y0, cy[j] * k - k - 2);
            int fx1 = Math.min(x1, cx[j] * k + k + 2), fy1 = Math.min(y1, cy[j] * k + k + 2);
            if (fx1 < fx0 || fy1 < fy0) continue;
            if (!fine.load(f, fx0, fy0, fx1 + tw, fy1 + th)) continue;
            double[] b = fine.bestSparse(t.full, 0, 0, fx1 - fx0, fy1 - fy0);
            if (best == null || b[0] > best.score) best = new Match(b[0], fx0 + (int) b[1] + tw / 2, fy0 + (int) b[2] + th / 2);
            if (best.score >= SURE) break; // a match this good is the button; the other candidates are not looked at
        }
        return best;
    }
}
