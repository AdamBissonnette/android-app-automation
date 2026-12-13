package com.aaa.daemon.core;

import java.io.File;
import java.io.IOException;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Random;

/**
 * aaa/walk.py run_steps, frame by frame: the zone step plays from every frame; tap steps and the idle
 * condition are searched every interval; idle taps follow the gap/repeat rhythm; config.json reloads when it
 * changes (not while the minigame is playing), keeping the learned timing unless the zone step itself changed.
 */
public final class StepRunner {
    public interface Tapper {
        /** Press at (x, y) for hold seconds, starting delay seconds from now. False when a press is still down. */
        boolean tap(int x, int y, double holdSeconds, double delaySeconds);
    }

    public interface Log {
        void line(String text);
    }

    private final File configFile;
    private final String mode;
    private final int liveW, liveH;
    private final ZoneEngine.ImageLoader images;
    private final Tapper tapper;
    private final Log log;
    private final Random random;
    private final Locator locator = new Locator();
    private final int[] rhythm = new int[5]; // gapLeft, dx, dy, axis (0 x, 1 y), holdLeft
    private double rhythmGap = 0.25;

    private volatile Map<String, Object> config;
    private List<Map<String, Object>> steps;
    private Map<String, Locator.Target> targets = new HashMap<>();
    private ZoneEngine zone;
    private Map<String, Object> zoneStep;
    private String zoneKey;
    private boolean playing, idleOk, idleLine;
    private String held;
    private double idleProbe = 0.05, nextProbe = Double.NEGATIVE_INFINITY;
    private double nextScan = Double.NEGATIVE_INFINITY, nextIdle = Double.NEGATIVE_INFINITY, nextCheck = Double.NEGATIVE_INFINITY;
    private long configStamp;

    private static final class Loaded {
        Map<String, Object> config;
        List<Map<String, Object>> steps;
        Map<String, Locator.Target> targets;
        Map<String, Object> zoneStep;
        String zoneKey;
        ZoneEngine zone;
        double sx, sy;
    }

    public StepRunner(File configFile, String mode, int liveW, int liveH, ZoneEngine.ImageLoader loader, Tapper tapper, Log log, Random random)
        throws IOException {
        this.configFile = configFile.getAbsoluteFile();
        this.mode = mode;
        this.liveW = liveW;
        this.liveH = liveH;
        final File base = this.configFile.getParentFile();
        this.images = path -> loader.load(new File(path).isAbsolute() ? path : new File(base, path).getPath());
        this.tapper = tapper;
        this.log = log;
        this.random = random;
        configStamp = this.configFile.lastModified();
        Loaded l = load();
        apply(l);
        if (l.sx != 1.0 || l.sy != 1.0) {
            List<Object> ref = Config.list(l.config.get("screen") != null ? l.config.get("screen") : Config.flatten(Config.load(this.configFile), mode).get("screen"));
            say(String.format(Locale.US, "screen: scaling %dx%d -> %dx%d", (int) Config.num(ref.get(0)), (int) Config.num(ref.get(1)), liveW, liveH));
        }
    }

    public ZoneEngine zone() { return zone; }

    public boolean playing() { return playing; }

    /** The flattened, screen-scaled mode config now in use. */
    public Map<String, Object> config() { return config; }

    /** The target package now in config (app or package), or null. Follows config reloads. */
    public String app() { return Config.appPackage(config); }

    /** Forget what was half-seen, as when the game left the front or the screen went off. */
    public void reset() {
        if (zone != null) zone.drop();
        playing = false;
        held = null;
        idleOk = false;
        idleLine = false;
        nextScan = Double.NEGATIVE_INFINITY;
    }

    private Loaded load() throws IOException {
        Map<String, Object> flat = Config.flatten(Config.load(configFile), mode);
        double[] s = Config.screenScale(flat, liveW, liveH);
        Map<String, Object> scaled = Config.scaleToScreen(flat, liveW, liveH);
        Config.checkSteps(mode, scaled);
        Loaded l = new Loaded();
        l.config = scaled;
        l.steps = Config.steps(scaled);
        l.sx = s[0];
        l.sy = s[1];
        l.targets = new HashMap<>();
        for (Map<String, Object> step : l.steps) {
            Object ident = step.get("stepIdentifier");
            if (ident instanceof String && !l.targets.containsKey(ident)) l.targets.put((String) ident, Locator.prepare(images.load((String) ident)));
            if ("zone".equals(step.get("type")) && l.zoneStep == null) l.zoneStep = step;
        }
        String cond = conditionImage(scaled);
        if (cond != null && !l.targets.containsKey(cond)) l.targets.put(cond, Locator.prepare(images.load(cond)));
        l.zoneKey = l.zoneStep == null ? null : Json.write(l.zoneStep) + "@" + s[0];
        if (l.zoneStep != null && !Objects.equals(l.zoneKey, zoneKey)) l.zone = new ZoneEngine(l.zoneStep, s[0], images);
        return l;
    }

    private void apply(Loaded l) {
        config = l.config;
        idleProbe = Config.idleProbe(l.config);
        locator.setLocalWindow((int) Math.round(160 * Math.max(l.sx, l.sy)));
        steps = l.steps;
        targets = l.targets;
        if (!Objects.equals(l.zoneKey, zoneKey)) {
            zone = l.zone;
            zoneStep = l.zoneStep;
            zoneKey = l.zoneKey;
            playing = false;
        }
    }

    private static String conditionImage(Map<String, Object> config) {
        Object idle = config.get("idle");
        if (!(idle instanceof Map)) return null;
        Object c = Config.map(idle).get("condition");
        String kind = Config.conditionKind(c);
        if ("onScreen".equals(kind) || "notOnScreen".equals(kind)) return (String) Config.list(c).get(1);
        return null;
    }

    private void maybeReload() {
        long stamp = configFile.lastModified();
        if (stamp == configStamp) return;
        configStamp = stamp;
        try {
            apply(load());
            say("config: reloaded" + (zone != null ? String.format(Locale.US, " (timing %.3f)", zone.timing()) : ""));
        } catch (IOException | RuntimeException e) {
            say("config: kept the old one (" + e.getMessage() + ")");
        }
    }

    /**
     * Whether a frame arriving now is worth looking at. Every frame while the minigame is on; otherwise only
     * when a zone check, a button scan, a tap or a config check is due. The capture drops the rest unread.
     */
    public boolean wants(double now) {
        if (playing || (zone != null && zone.seen())) return true;
        return now >= nextProbe || now >= nextScan || now >= nextCheck || (held == null && idleOk && now >= nextIdle);
    }

    /** One captured frame. now is seconds on a steady clock. */
    public void onFrame(Frame f, double now) {
        if (!playing && now >= nextCheck) {
            nextCheck = now + 0.5;
            maybeReload();
        }
        // Between rounds the zone is only looked for every idleProbe seconds; once it shows, every frame.
        ZoneEngine.Reading r = null;
        if (zone != null && (playing || zone.seen() || now >= nextProbe)) {
            nextProbe = now + idleProbe;
            r = zone.update(f, now);
        }
        if (r != null) logOutcome(r);
        Map<String, Object> ready = zoneReady(r);
        if (ready != null) {
            if (!playing) {
                playing = true;
                held = null;
                say(String.format(Locale.US, "%s: on (%.2f)", ready.get("name"), r.score));
            }
            if (r.entered) tapZone(r);
            return;
        }
        if (playing) {
            playing = false;
            say(String.format(Locale.US, "%s: left (%.2f)", zoneStep.get("name"), r == null ? 0.0 : r.score));
        }
        if (now >= nextScan) {
            double minimum = Config.num(config.get("match"), 0.9);
            locator.begin(f);
            Map<String, Object> matched = null;
            Locator.Match where = null;
            for (Map<String, Object> step : steps) {
                if ("zone".equals(step.get("type"))) {
                    if (r != null && r.active) {
                        playing = true;
                        held = null;
                        say(String.format(Locale.US, "%s: on (%.2f)", step.get("name"), r.score));
                        if (r.entered) tapZone(r);
                        nextScan = now + Config.num(config.get("interval"), 0.25);
                        return;
                    }
                    continue;
                }
                int[] at = tapPoint(step);
                Locator.Match m = locator.find(targets.get(step.get("stepIdentifier")), minimum, Config.searchBox(step), at[0], at[1]);
                if (m != null) {
                    matched = step;
                    where = m;
                    break;
                }
            }
            nextScan = now + Config.num(config.get("interval"), 0.25);
            idleOk = allowsIdle(minimum);
            if (matched == null) held = null;
            else if (!matched.get("name").equals(held)) {
                if (tapStep(matched, where.score)) held = (String) matched.get("name");
            }
        }
        if (held == null && idleOk && now >= nextIdle) {
            int[] p = idlePoint();
            if (p != null) nextIdle = now + idleTap(p);
        }
    }

    private Map<String, Object> zoneReady(ZoneEngine.Reading r) {
        if (r == null || !r.active) return null;
        for (Map<String, Object> step : steps) {
            if ("zone".equals(step.get("type"))) return step;
            if (step.get("stepIdentifier") != null) return null;
        }
        return null;
    }

    private boolean allowsIdle(double minimum) {
        Object idle = config.get("idle");
        if (!(idle instanceof Map) || Config.map(idle).isEmpty()) return false;
        Object c = Config.map(idle).get("condition");
        if (c == null || (c instanceof List && Config.list(c).isEmpty())) return true;
        String kind = Config.conditionKind(c);
        if ("onScreen".equals(kind) || "notOnScreen".equals(kind)) {
            boolean shown = locator.find(targets.get(Config.list(c).get(1)), minimum, Config.searchBox(Config.map(idle)), -1, -1) != null;
            return "onScreen".equals(kind) == shown;
        }
        if ("state".equals(kind)) {
            Object state = config.containsKey("state") ? config.get("state") : "stopped";
            return Objects.equals(state, Config.list(c).get(2));
        }
        return false;
    }

    private void logOutcome(ZoneEngine.Reading r) {
        if ("hit".equals(r.outcome)) say(String.format(Locale.US, "zone hit (timing %.3f)", r.timing));
        else if ("miss".equals(r.outcome)) {
            String change = r.timingWas != r.timing
                ? String.format(Locale.US, "timing %.3f -> %.3f", r.timingWas, r.timing)
                : String.format(Locale.US, "timing %.3f", r.timing);
            say("zone miss (" + r.missReason + "): " + change);
        } else if (r.miss) say("zone miss (no tap to blame)");
    }

    private void tapZone(ZoneEngine.Reading r) {
        String name = (String) zoneStep.get("name");
        int[] p = tapPoint(zoneStep);
        double[] range;
        try {
            range = Config.pressRange(zoneStep.get("pressDuration"), zoneStep.get("pressJitter"));
        } catch (IllegalArgumentException e) {
            say(name + ": " + e.getMessage());
            range = Config.DEFAULT_HOLD.clone();
        }
        if (!tap(p[0], p[1], name, spread(zoneStep), uniform(range[0], range[1]), r.delay, null)) return;
        StringBuilder line = new StringBuilder(String.format(Locale.US, "  %.2f zone ", r.score));
        line.append(r.hasSpan ? (r.spanLo + "-" + r.spanHi + " (" + (r.spanHi - r.spanLo) + "px)") : "covered");
        if (!Double.isNaN(r.vx)) line.append(String.format(Locale.US, " vx %+.0fpx/s", r.vx));
        if (!Double.isNaN(r.tCenter)) line.append(String.format(Locale.US, " center in %.0fms, exit in %.0fms", r.tCenter * 1000, r.tExit * 1000));
        if (r.delay > 0) line.append(String.format(Locale.US, " tap +%.0fms", r.delay * 1000));
        say(line.toString());
    }

    private boolean tapStep(Map<String, Object> step, double score) {
        int[] p = tapPoint(step);
        return tap(p[0], p[1], (String) step.get("name"), spread(step), uniform(Config.DEFAULT_HOLD[0], Config.DEFAULT_HOLD[1]), 0, score);
    }

    private boolean tap(int x, int y, String label, int[] spread, double hold, double delay, Double score) {
        if (spread[0] > 0) x += randint(-spread[0], spread[0]);
        if (spread[1] > 0) y += randint(-spread[1], spread[1]);
        Object maxY = config.get("maxY");
        if (Config.isNum(maxY) && y > Config.num(maxY)) {
            say(label + ": skipped " + x + "," + y);
            return false;
        }
        if (!tapper.tap(x, y, hold, delay)) {
            say(label + ": skipped " + x + "," + y + " (press still down)");
            return false;
        }
        if ("idle".equals(label)) {
            if (!idleLine) {
                log.line("idle");
                idleLine = true;
            }
            return true;
        }
        if (score == null) say(label + ": tapped at " + x + "," + y);
        else say(String.format(Locale.US, "%s: clicked at %d,%d (%.2f)", label, x, y, score));
        return true;
    }

    private int[] tapPoint(Map<String, Object> step) {
        if (step.containsKey("tapX") && step.containsKey("tapY")) return new int[] {(int) Config.num(step.get("tapX")), (int) Config.num(step.get("tapY"))};
        return new int[] {(int) Config.num(config.get("defaultTapX")), (int) Config.num(config.get("defaultTapY"))};
    }

    private int[] idlePoint() {
        Map<String, Object> idle = Config.map(config.get("idle"));
        if (idle.containsKey("x") && idle.containsKey("y")) return new int[] {(int) Config.num(idle.get("x")), (int) Config.num(idle.get("y"))};
        if (config.containsKey("defaultTapX") && config.containsKey("defaultTapY")) return tapPoint(java.util.Collections.<String, Object>emptyMap());
        return null;
    }

    /** One idle tap in the gap/repeat rhythm of walk.py: same spot a few times, then a nudge on one axis. */
    private double idleTap(int[] p) {
        Map<String, Object> idle = Config.map(config.get("idle"));
        Object repeat = idle.get("repeat");
        Object j = config.get("jitter");
        int jitter = Config.isNum(j) ? (int) Config.num(j) : j instanceof List && !Config.list(j).isEmpty() ? (int) Config.num(Config.list(j).get(0)) : 0;
        if (rhythm[0] <= 0) {
            rhythmGap = gapSpan(idle.get("gap"));
            rhythm[0] = count(repeat);
        }
        rhythm[0]--;
        if (rhythm[4] <= 0) {
            if (jitter != 0) {
                if (rhythm[3] == 0) {
                    rhythm[1] = randint(-jitter, jitter);
                    rhythm[3] = 1;
                } else {
                    rhythm[2] = randint(-jitter, jitter);
                    rhythm[3] = 0;
                }
            }
            rhythm[4] = count(repeat);
        }
        rhythm[4]--;
        tap(p[0] + rhythm[1], p[1] + rhythm[2], "idle", new int[] {0, 0}, uniform(Config.DEFAULT_HOLD[0], Config.DEFAULT_HOLD[1]), 0, null);
        return rhythmGap;
    }

    private int count(Object spec) {
        int lo = 1, hi = 5;
        if (spec instanceof Map) {
            lo = (int) Config.num(Config.map(spec).get("min"), 1);
            hi = (int) Config.num(Config.map(spec).get("max"), 5);
        }
        if (lo > hi) { int t = lo; lo = hi; hi = t; }
        return randint(Math.max(1, lo), Math.max(1, hi));
    }

    private double gapSpan(Object spec) {
        double lo = 0.15, hi = 0.7;
        if (spec instanceof Map) {
            lo = Config.num(Config.map(spec).get("min"), lo);
            hi = Config.num(Config.map(spec).get("max"), hi);
        }
        return lo <= hi ? uniform(lo, hi) : uniform(hi, lo);
    }

    private static int[] spread(Map<String, Object> step) {
        Object j = step.get("jitter");
        if (j == null || Boolean.FALSE.equals(j)) return new int[] {0, 0};
        if (Boolean.TRUE.equals(j)) return new int[] {1, 1};
        if (Config.isNum(j)) {
            int v = Math.abs((int) Config.num(j));
            return new int[] {v, v};
        }
        if (j instanceof List && !Config.list(j).isEmpty()) {
            List<Object> l = Config.list(j);
            int x = Math.abs((int) Config.num(l.get(0)));
            int y = Math.abs((int) Config.num(l.size() > 1 ? l.get(1) : l.get(0)));
            return new int[] {x, y};
        }
        return new int[] {0, 0};
    }

    private int randint(int lo, int hi) {
        return lo + random.nextInt(hi - lo + 1);
    }

    private double uniform(double lo, double hi) {
        return lo + random.nextDouble() * (hi - lo);
    }

    private void say(String text) {
        idleLine = false;
        log.line(text);
    }
}
