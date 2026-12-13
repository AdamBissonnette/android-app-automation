package com.aaa.daemon.core;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

/**
 * aaa/minigames/zone.py on the JVM: a target colour crossing a zone colour inside a box.
 *
 * The target's speed is a least-squares fit over its last window positions (reset on a reversal or a gap).
 * timing is how many seconds a tap takes to land. A tap is scheduled delay seconds ahead (sub-frame) so it
 * lands on the aim point (zone centre or near edge), and only if the target, counting half of its own half
 * width, is still inside the zone when it lands. An optional miss box watches for a #RRGGBB flash; each tap is
 * then followed until the zone jumps (hit) or the flash shows (miss, early or late), and autoTune moves timing.
 */
public final class ZoneEngine {
    static final double MIN_SPEED = 20.0; // px/s. Slower is jitter, not a moving target
    static final double BOUNCE = 2; // px back against the direction that counts as a reversal
    static final double JUMP = 25; // px the zone centre moves after a hit
    static final double GAP = 0.25; // s without the target before positions start over
    static final double REACH = 0.5; // share of the target's half width that still counts as inside
    static final double PENDING = 0.6; // s after a tap that a hit or a miss can still be told apart
    static final int CLEAR = 2; // frames without the miss colour before the next one counts
    static final double REFRACTORY = 0.25; // s after a miss before the next one counts

    public interface ImageLoader {
        RgbImage load(String path) throws IOException;
    }

    /** One frame's result. The engine reuses this object; copy fields you keep. */
    public static final class Reading {
        public boolean active, entered, miss;
        public double score;
        public boolean hasSpan;
        public int spanLo, spanHi;
        public boolean hasTarget;
        public int targetLo, targetHi;
        public double vx = Double.NaN, tCenter = Double.NaN, tExit = Double.NaN, delay;
        public String outcome, missReason;
        public double timingWas, timing;
    }

    private static final class Pending {
        final double t, vx;
        final int lo, hi;

        Pending(double t, double vx, int lo, int hi) {
            this.t = t;
            this.vx = vx;
            this.lo = lo;
            this.hi = hi;
        }
    }

    public final String name;
    final int[] bbox;
    final double scoreMin;
    final List<Template> activeTemplates = new ArrayList<>();
    final int[] activeHsv, zoneHsv, targetHsv;
    final int rowTop, rowBottom; // -1 means the whole box
    double timing;
    final boolean aimCenter;
    final double margin, cooldown;
    final int window;
    // miss
    final int[] missBox;
    final int missRgb;
    final double missTol2;
    final int missMin;
    // autoTune
    final boolean tune;
    final double tuneStep, tuneMin, tuneMax;
    // thresholds that follow the screen width
    final double minSpeed, bounce, jump, minWidth, gap;

    // state
    boolean seen, armed, latched;
    double gone = Double.NaN;
    int outside;
    boolean hasSpan;
    int spanLo, spanHi;
    final double[] st, sx;
    int n;
    double lastTap = Double.NaN;
    Pending pending;
    int missClear = CLEAR;
    double missAt = Double.NaN;
    private final Planes band = new Planes();
    private int[] zoneCount = new int[0], targetCount = new int[0], runLo = new int[0], runHi = new int[0];
    private final int[] hintX;
    private boolean tHas, inside;
    private int tLo, tHi;
    private final Reading r = new Reading();

    public ZoneEngine(Map<String, Object> step, double scaleX, ImageLoader loader) throws IOException {
        name = step.get("name") instanceof String ? (String) step.get("name") : "zone";
        bbox = box(step.get("bbox"), name + " needs bbox: [x1, y1, x2, y2].");
        scoreMin = Config.num(step.get("score"), 0.45);
        Object active = step.get("active");
        if (active instanceof String) activeTemplates.add(new Template(load(loader, (String) active)));
        else if (active instanceof List && !Config.list(active).isEmpty() && allStrings(Config.list(active))) {
            for (Object o : Config.list(active)) activeTemplates.add(new Template(load(loader, (String) o)));
        }
        activeHsv = activeTemplates.isEmpty() ? color(active, loader) : null;
        zoneHsv = color(step.get("zone"), loader);
        targetHsv = color(step.get("targetColor"), loader);
        int[] rows = activeTemplates.isEmpty() ? null : rows(activeTemplates.get(0).image, zoneHsv);
        rowTop = rows == null ? -1 : rows[0];
        rowBottom = rows == null ? -1 : rows[1];
        hintX = new int[activeTemplates.size()];
        Arrays.fill(hintX, -1);
        Object t = step.get("timing");
        timing = Config.isNum(t) ? Config.num(t) : 0;
        Object aim = step.containsKey("aim") ? step.get("aim") : "center";
        if (!"center".equals(aim) && !"edge".equals(aim)) throw new IllegalArgumentException(name + " aim must be center or edge.");
        aimCenter = "center".equals(aim);
        margin = Config.num(step.get("margin"), 0.015);
        cooldown = Config.num(step.get("cooldown"), 0.18);
        window = Math.max(2, (int) Config.num(step.get("window"), 6));
        st = new double[window + 1];
        sx = new double[window + 1];

        Object miss = step.get("miss");
        if (miss instanceof Map && !Config.map(miss).isEmpty()) {
            Map<String, Object> m = Config.map(miss);
            int rgb = ColorUtil.hex(m.get("color"));
            if (!(m.get("bbox") instanceof List) || Config.list(m.get("bbox")).size() != 4 || rgb < 0) {
                throw new IllegalArgumentException(name + " miss needs bbox: [x1, y1, x2, y2] and color: #RRGGBB.");
            }
            missBox = box(m.get("bbox"), "");
            missRgb = rgb;
            double tol = Config.num(m.get("tolerance"), 45);
            missTol2 = tol * tol;
            missMin = (int) Config.num(m.get("minPixels"), 16);
        } else {
            missBox = null;
            missRgb = -1;
            missTol2 = 0;
            missMin = 0;
        }
        Object at = step.get("autoTune");
        boolean on = at != null && !Boolean.FALSE.equals(at) && !(at instanceof Map && Config.map(at).isEmpty());
        if (at instanceof Map && Boolean.FALSE.equals(Config.map(at).get("enabled"))) on = false;
        if (on && missBox == null) throw new IllegalArgumentException(name + " autoTune needs a miss box.");
        Map<String, Object> a = at instanceof Map ? Config.map(at) : java.util.Collections.<String, Object>emptyMap();
        tune = on;
        tuneStep = Config.num(a.get("step"), 0.01);
        tuneMin = Config.num(a.get("min"), 0.0);
        tuneMax = Config.num(a.get("max"), 0.25);
        if (on && (tuneStep <= 0 || tuneMin > tuneMax)) throw new IllegalArgumentException(name + " autoTune needs a step above 0 and min not above max.");

        double s = scaleX > 0 ? scaleX : 1.0;
        minSpeed = MIN_SPEED * s;
        bounce = BOUNCE * s;
        jump = JUMP * s;
        minWidth = 8 * s;
        gap = 6 * s;
    }

    public double timing() { return timing; }

    public void setTiming(double value) { timing = value; }

    public boolean seen() { return seen; }

    /** One frame taken at now seconds. */
    public Reading update(Frame f, double now) {
        r.active = r.entered = r.miss = false;
        r.outcome = r.missReason = null;
        r.vx = r.tCenter = r.tExit = Double.NaN;
        r.delay = 0;
        r.hasTarget = false;
        r.timingWas = timing;
        if (seen) watchMiss(f, now);
        if (pending != null && now - pending.t > PENDING) pending = null;
        frame(f, now);
        r.timing = timing;
        return r;
    }

    private void frame(Frame f, double now) {
        boolean ok = band.load(f, bbox[0], bbox[1], bbox[2], bbox[3]);
        double score = ok ? score() : 0.0;
        r.score = score;
        if (score < scoreMin) {
            if (!seen) {
                spanOut();
                return;
            }
            if (Double.isNaN(gone)) gone = now;
            else if (now - gone > 0.4) {
                seen = false;
                reset();
                r.hasSpan = false;
                return;
            }
            r.active = true;
            spanOut();
            return;
        }
        seen = true;
        gone = Double.NaN;
        boolean hadSpan = hasSpan;
        int bLo = spanLo, bHi = spanHi;
        presence();
        boolean jumped = hadSpan && hasSpan && Math.abs((bLo + bHi) / 2.0 - (spanLo + spanHi) / 2.0) > jump;
        if (!Double.isNaN(lastTap) && jumped) {
            latched = false;
            armed = true;
            outside = 0;
            lastTap = Double.NaN;
        }
        if (pending != null && jumped) {
            r.outcome = "hit";
            pending = null;
        }
        double vx = follow(now);
        if (inside) outside = 0;
        else {
            if (tHas && hasSpan) armed = true;
            if (latched && ++outside >= 4) latched = false;
        }
        if (tHas && hasSpan && !Double.isNaN(vx) && Math.abs(vx) >= minSpeed) {
            double center = (tLo + tHi) / 2.0;
            int sign = vx > 0 ? 1 : -1;
            double near = vx > 0 ? spanLo : spanHi, far = vx > 0 ? spanHi : spanLo;
            double reach = REACH * (tHi - tLo) / 2.0;
            double tCenter = ((spanLo + spanHi) / 2.0 - center) / vx;
            double tExit = (far + sign * reach - center) / vx;
            double tAim = aimCenter ? tCenter : (near - center) / vx;
            r.tCenter = tCenter;
            r.tExit = tExit;
            if (armed && !latched && (Double.isNaN(lastTap) || now - lastTap >= cooldown)) {
                // The tap goes out wait seconds from now and lands timing seconds later. Past the aim point it goes now.
                double wait = tAim - timing;
                if (wait <= lookahead() && tExit >= Math.max(timing, 0) + Math.max(wait, 0) + margin(vx)) {
                    r.entered = true;
                    r.delay = Math.max(wait, 0);
                    latched = true;
                    armed = false;
                    outside = 0;
                    lastTap = now + r.delay;
                    if (missBox != null) pending = new Pending(now + r.delay, vx, spanLo, spanHi);
                }
            }
        }
        r.active = true;
        r.vx = vx;
        r.hasTarget = tHas;
        r.targetLo = tLo;
        r.targetHi = tHi;
        spanOut();
    }

    private void spanOut() {
        r.hasSpan = hasSpan;
        r.spanLo = spanLo;
        r.spanHi = spanHi;
    }

    private void watchMiss(Frame f, double now) {
        if (missBox == null) return;
        if (!missShows(f)) {
            missClear++;
            return;
        }
        boolean fresh = missClear >= CLEAR && (Double.isNaN(missAt) || now - missAt >= REFRACTORY);
        missClear = 0;
        if (!fresh) return;
        missAt = now;
        r.miss = true;
        if (pending != null) settleMiss(now);
    }

    private void settleMiss(double now) {
        Pending p = pending;
        pending = null;
        r.outcome = "miss";
        String reason = "ambiguous";
        // A bounce since the tap flips the direction, and then early or late cannot be told.
        if (n > 1 && now - st[n - 1] <= 0.1 && Math.abs(p.vx) >= minSpeed && velocity() * p.vx > 0) {
            reason = verdict(sx[n - 1], p.lo, p.hi, p.vx);
        }
        r.missReason = reason;
        if (tune && !"ambiguous".equals(reason)) {
            double move = "late".equals(reason) ? tuneStep : -tuneStep;
            timing = Math.round(Math.min(Math.max(timing + move, tuneMin), tuneMax) * 10000.0) / 10000.0;
        }
    }

    static String verdict(double center, int lo, int hi, double vx) {
        int sign = vx > 0 ? 1 : -1;
        double near = vx > 0 ? lo : hi, far = vx > 0 ? hi : lo;
        if ((center - near) * sign < 0) return "early";
        if ((center - far) * sign > 0) return "late";
        return "ambiguous";
    }

    boolean missShows(Frame f) {
        int x1 = missBox[0], y1 = missBox[1], x2 = missBox[2], y2 = missBox[3];
        if (x1 < 0 || y1 < 0 || x2 > f.width() || y2 > f.height() || x2 <= x1 || y2 <= y1) return false;
        int count = 0;
        for (int y = y1; y < y2; y++) {
            for (int x = x1; x < x2; x++) {
                if (ColorUtil.within(f.rgb(x, y), missRgb, missTol2) && ++count >= missMin) return true;
            }
        }
        return count >= missMin;
    }

    /** Adds the target's centre. Signed px/s, or NaN. */
    private double follow(double now) {
        if (!tHas) return Double.NaN;
        double center = (tLo + tHi) / 2.0;
        if (n > 0 && now - st[n - 1] > GAP) n = 0;
        if (n > 0 && now <= st[n - 1]) return n > 1 ? velocity() : Double.NaN;
        if (n > 1) {
            double step = center - sx[n - 1];
            if (Math.abs(step) > bounce && step * velocity() < 0) {
                st[0] = st[n - 1];
                sx[0] = sx[n - 1];
                n = 1;
                // A new pass starts here, so the last one must not hold it back.
                latched = false;
                armed = hasSpan;
                outside = 0;
            }
        }
        st[n] = now;
        sx[n] = center;
        n++;
        if (n > window) {
            int drop = n - window;
            System.arraycopy(st, drop, st, 0, window);
            System.arraycopy(sx, drop, sx, 0, window);
            n = window;
        }
        return n > 1 ? velocity() : Double.NaN;
    }

    /** Least-squares slope of x over t in px/s. */
    double velocity() {
        double mt = 0, mx = 0;
        for (int i = 0; i < n; i++) { mt += st[i]; mx += sx[i]; }
        mt /= n;
        mx /= n;
        double spread = 0, cov = 0;
        for (int i = 0; i < n; i++) {
            double dt = st[i] - mt;
            spread += dt * dt;
            cov += dt * (sx[i] - mx);
        }
        return spread <= 0 ? 0.0 : cov / spread;
    }

    /** margin, but never more than a quarter of the time a tiny zone spends half-crossed. */
    private double margin(double vx) {
        double half = (spanHi - spanLo) / 2.0 + REACH * (tHi - tLo) / 2.0;
        return Math.min(margin, 0.25 * half / Math.abs(vx));
    }

    /** About two frames ahead of the aim point, so no pass is skipped. */
    double lookahead() {
        double frame = 0;
        for (int i = Math.max(1, n - 3); i < n; i++) frame = Math.max(frame, st[i] - st[i - 1]);
        return Math.min(Math.max(2 * frame, 0.035), 0.05);
    }

    /** Left cap first; the right one only when the left misses. Tries the last place first. */
    private double score() {
        int w = band.w, h = band.h;
        if (activeTemplates.isEmpty()) {
            int count = 0;
            for (int i = 0; i < w * h; i++) {
                if (ColorUtil.near(ColorUtil.hsv(band.px[i]), activeHsv) && ++count >= 12) return 1.0;
            }
            return 0.0;
        }
        double best = 0.0;
        for (int k = 0; k < activeTemplates.size(); k++) {
            Template t = activeTemplates.get(k);
            if (h < t.h || w < t.w) continue;
            double s = -2;
            if (hintX[k] >= 0) {
                double[] b = band.best(t, hintX[k] - 3, 0, hintX[k] + 3, h - t.h, scoreMin);
                s = b[0];
                if (s < scoreMin) s = -2;
            }
            if (s < scoreMin) {
                double[] b = band.best(t, 0, 0, w - t.w, h - t.h, 2);
                s = b[0];
                if (s >= scoreMin) hintX[k] = (int) b[1];
            }
            if (s >= scoreMin) return s;
            best = Math.max(best, s);
        }
        return best;
    }

    /** The target's column span and whether it overlaps the zone; keeps the zone span. */
    private void presence() {
        int w = band.w;
        int top = rowTop >= 0 ? rowTop : 0, bottom = rowTop >= 0 ? rowBottom : band.h;
        tHas = false;
        inside = false;
        if (band.h < bottom) return;
        if (zoneCount.length < w) {
            zoneCount = new int[w];
            targetCount = new int[w];
            runLo = new int[w];
            runHi = new int[w];
        }
        Arrays.fill(zoneCount, 0, w, 0);
        Arrays.fill(targetCount, 0, w, 0);
        for (int y = top; y < bottom; y++) {
            int row = y * w;
            for (int x = 0; x < w; x++) {
                int hsv = ColorUtil.hsv(band.px[row + x]);
                if (ColorUtil.near(hsv, zoneHsv)) zoneCount[x]++;
                if (ColorUtil.near(hsv, targetHsv)) targetCount[x]++;
            }
        }
        // Zone: runs of columns, pieces with a target-sized gap merged, the widest kept.
        int runs = 0, prev = -1;
        for (int x = 0; x < w; x++) {
            if (zoneCount[x] < 2) continue;
            if (runs == 0 || x - prev > gap) {
                runLo[runs] = x;
                runs++;
            }
            runHi[runs - 1] = x;
            prev = x;
        }
        if (runs > 0) {
            int m = 0;
            for (int i = 1; i < runs; i++) {
                if (runLo[i] - runHi[m] <= 10 * gap) runHi[m] = runHi[i];
                else {
                    m++;
                    runLo[m] = runLo[i];
                    runHi[m] = runHi[i];
                }
            }
            int bestI = 0;
            for (int i = 1; i <= m; i++) if (runHi[i] - runLo[i] > runHi[bestI] - runLo[bestI]) bestI = i;
            remember(runLo[bestI], runHi[bestI]);
        }
        // Target: the longest run of columns, if at least 5 columns show it.
        int cols = 0, start = -1, bLo = 0, bHi = 0;
        prev = -1;
        for (int x = 0; x < w; x++) {
            if (targetCount[x] < 3) continue;
            if (cols == 0) {
                start = x;
                bLo = bHi = x;
            } else if (x - prev > gap) {
                if (prev - start > bHi - bLo) { bLo = start; bHi = prev; }
                start = x;
            }
            prev = x;
            cols++;
        }
        if (cols >= 5) {
            if (prev - start > bHi - bLo) { bLo = start; bHi = prev; }
            if (bHi - bLo >= minWidth) {
                tHas = true;
                tLo = bLo;
                tHi = bHi;
            }
        }
        inside = hasSpan && tHas && tLo <= spanHi && spanLo <= tHi;
    }

    /** Keep a few bright pixels from replacing the span they were covered from. */
    private void remember(int lo, int hi) {
        if (hasSpan) {
            double oldMid = (spanLo + spanHi) / 2.0, newMid = (lo + hi) / 2.0;
            int oldW = spanHi - spanLo, newW = hi - lo;
            if (Math.abs(oldMid - newMid) < 40 && newW < 15 && newW < oldW) return;
        }
        hasSpan = true;
        spanLo = lo;
        spanHi = hi;
    }

    /** The picture is gone, so the box is not a minigame any more. */
    public void drop() {
        seen = false;
        reset();
    }

    private void reset() {
        hasSpan = false;
        gone = Double.NaN;
        outside = 0;
        armed = false;
        latched = false;
        n = 0;
        lastTap = Double.NaN;
        pending = null;
        missClear = CLEAR;
    }

    private static boolean allStrings(List<Object> items) {
        for (Object o : items) if (!(o instanceof String)) return false;
        return true;
    }

    private static int[] box(Object o, String error) {
        if (!(o instanceof List) || Config.list(o).size() != 4) throw new IllegalArgumentException(error);
        int[] b = new int[4];
        for (int i = 0; i < 4; i++) b[i] = (int) Config.num(Config.list(o).get(i));
        return b;
    }

    private static RgbImage load(ImageLoader loader, String path) throws IOException {
        if (loader == null) throw new IOException("No image loader for " + path);
        return loader.load(path);
    }

    /** [h, s, v], #RRGGBB, or the median HSV of an image's saturated pixels. Truncated like Python int(). */
    static int[] color(Object value, ImageLoader loader) throws IOException {
        int rgb = ColorUtil.hex(value);
        if (rgb >= 0) return ColorUtil.hsvTriple(rgb);
        if (value instanceof String) {
            RgbImage img = load(loader, (String) value);
            int[][] ch = new int[3][img.w * img.h];
            int k = 0;
            for (int i = 0; i < img.w * img.h; i++) {
                int hsv = ColorUtil.hsv(img.px[i]);
                if (((hsv >> 8) & 255) > 80) {
                    ch[0][k] = (hsv >> 16) & 255;
                    ch[1][k] = (hsv >> 8) & 255;
                    ch[2][k] = hsv & 255;
                    k++;
                }
            }
            if (k < 5) throw new IllegalArgumentException(value + " has no color to sample.");
            int[] out = new int[3];
            for (int c = 0; c < 3; c++) {
                int[] v = Arrays.copyOf(ch[c], k);
                Arrays.sort(v);
                out[c] = (int) (k % 2 == 1 ? v[k / 2] : (v[k / 2 - 1] + v[k / 2]) / 2.0);
            }
            return out;
        }
        if (value instanceof List && Config.list(value).size() == 3) {
            int[] out = new int[3];
            for (int i = 0; i < 3; i++) out[i] = (int) Config.num(Config.list(value).get(i));
            return out;
        }
        throw new IllegalArgumentException("A zone color must be [h, s, v] or an image.");
    }

    /** Rows of the reference where the zone colour sits, as {top, bottom}. null uses the whole box. */
    static int[] rows(RgbImage img, int[] zoneHsv) {
        int first = -1, last = -1;
        for (int y = 0; y < img.h; y++) {
            for (int x = 0; x < img.w; x++) {
                if (ColorUtil.near(ColorUtil.hsv(img.px[y * img.w + x]), zoneHsv)) {
                    if (first < 0) first = y;
                    last = y;
                    break;
                }
            }
        }
        return first < 0 ? null : new int[] {first, last + 1};
    }
}
