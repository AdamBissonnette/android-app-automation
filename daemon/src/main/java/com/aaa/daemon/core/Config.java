package com.aaa.daemon.core;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** The Python runner's config.json: flattening a mode, screen scaling and checks, as aaa/walk.py does them. */
public final class Config {
    private Config() {}

    /** Seconds a tap stays down when pressDuration is not set, as in aaa/stream.py. */
    public static final double[] DEFAULT_HOLD = {0.025, 0.040};

    public static Map<String, Object> load(File file) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (InputStream in = new FileInputStream(file)) {
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
        }
        Object root = Json.parse(new String(out.toByteArray(), StandardCharsets.UTF_8));
        if (!(root instanceof Map)) throw new IllegalArgumentException(file + " must hold a JSON object.");
        return map(root);
    }

    /** One mode's keys, with interval, match, jitter, pace and min_confidence from the top level, and screen unless the mode has its own. */
    public static Map<String, Object> flatten(Map<String, Object> config, String mode) {
        Object modes = config.get("modes");
        if (!(modes instanceof Map) || !(map(modes).get(mode) instanceof Map)) {
            String names = modes instanceof Map && !map(modes).isEmpty() ? String.join(", ", map(modes).keySet()) : "none";
            throw new IllegalArgumentException("No mode '" + mode + "'. Modes: " + names + ".");
        }
        Map<String, Object> flat = map(deepCopy(map(modes).get(mode)));
        for (String key : new String[] {"interval", "match", "jitter", "pace", "min_confidence", "idleProbe"}) {
            if (config.containsKey(key)) flat.put(key, deepCopy(config.get(key)));
        }
        if (config.containsKey("screen") && !flat.containsKey("screen")) flat.put("screen", deepCopy(config.get("screen")));
        // The target app (app, or its alias package) and the web port: top level unless the mode sets its own.
        if (!flat.containsKey("app") && !flat.containsKey("package")) {
            if (config.containsKey("app")) flat.put("app", deepCopy(config.get("app")));
            if (config.containsKey("package")) flat.put("package", deepCopy(config.get("package")));
        }
        if (config.containsKey("port") && !flat.containsKey("port")) flat.put("port", deepCopy(config.get("port")));
        if (config.containsKey("volumeToggle") && !flat.containsKey("volumeToggle")) flat.put("volumeToggle", deepCopy(config.get("volumeToggle")));
        for (String key : new String[] {"updateUrl", "updateTokenFile"}) {
            if (config.containsKey(key) && !flat.containsKey(key)) flat.put(key, deepCopy(config.get(key)));
        }
        return flat;
    }

    /** {sx, sy} from the config's reference screen to the live size. {1, 1} when there is none or they match. */
    public static double[] screenScale(Map<String, Object> config, int liveW, int liveH) {
        Object ref = config.get("screen");
        if (ref == null) return new double[] {1, 1};
        if (!(ref instanceof List) || list(ref).size() != 2 || !isNum(list(ref).get(0)) || !isNum(list(ref).get(1))
            || num(list(ref).get(0)) <= 0 || num(list(ref).get(1)) <= 0) {
            throw new IllegalArgumentException("screen must be [width, height], two numbers above 0.");
        }
        double rw = num(list(ref).get(0)), rh = num(list(ref).get(1));
        if (liveW <= 0 || liveH <= 0 || (liveW == (int) rw && liveH == (int) rh)) return new double[] {1, 1};
        return new double[] {liveW / rw, liveH / rh};
    }

    /** A copy of a flattened mode with its positions moved from screen to the live size. The same map when nothing moves. */
    public static Map<String, Object> scaleToScreen(Map<String, Object> config, int liveW, int liveH) {
        double[] s = screenScale(config, liveW, liveH);
        double sx = s[0], sy = s[1];
        if (sx == 1.0 && sy == 1.0) return config;
        Map<String, Object> out = map(deepCopy(config));
        scaleKey(out, "defaultTapX", sx);
        scaleKey(out, "defaultTapY", sy);
        scaleKey(out, "maxY", sy);
        for (String key : new String[] {"idle", "spot"}) {
            if (out.get(key) instanceof Map) {
                scaleKey(map(out.get(key)), "x", sx);
                scaleKey(map(out.get(key)), "y", sy);
            }
        }
        if (out.get("idle") instanceof Map && map(out.get("idle")).get("searchBox") instanceof List && list(map(out.get("idle")).get("searchBox")).size() == 4) {
            map(out.get("idle")).put("searchBox", scaleBox(list(map(out.get("idle")).get("searchBox")), sx, sy));
        }
        if (out.containsKey("jitter")) out.put("jitter", scaleJitter(out.get("jitter"), sx, sy));
        if (out.get("torches") instanceof List && list(out.get("torches")).size() == 4) out.put("torches", scaleBox(list(out.get("torches")), sx, sy));
        for (Map<String, Object> step : steps(out)) {
            if (step.get("searchBox") instanceof List && list(step.get("searchBox")).size() == 4) step.put("searchBox", scaleBox(list(step.get("searchBox")), sx, sy));
            scaleKey(step, "tapX", sx);
            scaleKey(step, "tapY", sy);
            if (step.containsKey("jitter")) step.put("jitter", scaleJitter(step.get("jitter"), sx, sy));
            if ("zone".equals(step.get("type"))) {
                if (step.get("bbox") instanceof List && list(step.get("bbox")).size() == 4) step.put("bbox", scaleBox(list(step.get("bbox")), sx, sy));
                if (step.get("miss") instanceof Map) {
                    Map<String, Object> miss = map(step.get("miss"));
                    if (miss.get("bbox") instanceof List && list(miss.get("bbox")).size() == 4) miss.put("bbox", scaleBox(list(miss.get("bbox")), sx, sy));
                    if (miss.containsKey("minPixels")) miss.put("minPixels", (double) Math.max(1, (long) Math.rint(num(miss.get("minPixels")) * sx * sy)));
                }
                step.put("_scale_x", sx);
            }
        }
        return out;
    }

    private static void scaleKey(Map<String, Object> m, String key, double s) {
        if (isNum(m.get(key))) m.put(key, (double) Math.rint(num(m.get(key)) * s));
    }

    private static List<Object> scaleBox(List<Object> box, double sx, double sy) {
        List<Object> out = new ArrayList<>();
        for (int k = 0; k < 4; k++) out.add(Math.rint(num(box.get(k)) * (k % 2 == 0 ? sx : sy)));
        return out;
    }

    private static Object scaleJitter(Object jitter, double sx, double sy) {
        if (jitter instanceof List) {
            List<Object> j = list(jitter);
            double jx = j.isEmpty() ? 0 : num(j.get(0));
            double jy = j.size() > 1 ? num(j.get(1)) : jx;
            List<Object> out = new ArrayList<>();
            out.add(Math.rint(jx * sx));
            out.add(Math.rint(jy * sy));
            return out;
        }
        if (isNum(jitter)) {
            if (sx == sy) return jitter;
            List<Object> out = new ArrayList<>();
            out.add(Math.rint(num(jitter) * sx));
            out.add(Math.rint(num(jitter) * sy));
            return out;
        }
        return jitter;
    }

    /** {x1, y1, x2, y2} from a step's or idle's searchBox, where a button picture must lie. null when not set. */
    public static int[] searchBox(Map<String, Object> m) {
        Object o = m.get("searchBox");
        if (o == null) return null;
        if (!(o instanceof List) || list(o).size() != 4) throw new IllegalArgumentException("searchBox must be [x1, y1, x2, y2].");
        int[] b = new int[4];
        for (int i = 0; i < 4; i++) {
            if (!isNum(list(o).get(i))) throw new IllegalArgumentException("searchBox must be [x1, y1, x2, y2].");
            b[i] = (int) num(list(o).get(i));
        }
        if (b[2] <= b[0] || b[3] <= b[1]) throw new IllegalArgumentException("searchBox needs x2 above x1 and y2 above y1.");
        return b;
    }

    /** Seconds between zone checks while waiting for the minigame to start. Every frame once it has. */
    public static double idleProbe(Map<String, Object> config) {
        Object v = config.get("idleProbe");
        if (v == null) return 0.05;
        if (!isNum(v) || num(v) < 0 || num(v) > 1) throw new IllegalArgumentException("idleProbe must be seconds from 0 to 1.");
        return num(v);
    }

    /** Whether Volume Down x3 pauses and resumes. true unless volumeToggle is false. */
    public static boolean volumeToggle(Map<String, Object> config) {
        Object v = config.get("volumeToggle");
        if (v == null) return true;
        if (!(v instanceof Boolean)) throw new IllegalArgumentException("volumeToggle must be true or false.");
        return (Boolean) v;
    }

    /** Default port of the localhost web toggle. */
    public static final int DEFAULT_PORT = 8765;

    /** The target Android package from app (or its alias package), trimmed. null when unset or blank. */
    public static String appPackage(Map<String, Object> config) {
        for (String key : new String[] {"app", "package"}) {
            Object v = config.get(key);
            if (v == null) continue;
            if (!(v instanceof String)) throw new IllegalArgumentException(key + " must be an Android package name like com.example.game.");
            String s = ((String) v).trim();
            if (s.isEmpty()) continue;
            if (!s.matches("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z0-9_]+)*")) {
                throw new IllegalArgumentException(key + " must be an Android package name like com.example.game, not '" + s + "'.");
            }
            return s;
        }
        return null;
    }

    /** The web toggle port: the command line's if given, else config port, else 8765. 0 turns it off. */
    public static int port(Map<String, Object> config, Integer cli) {
        Object v = cli != null ? (Object) cli.doubleValue() : config.get("port");
        if (v == null) return DEFAULT_PORT;
        if (!isNum(v) || num(v) != Math.rint(num(v)) || num(v) < 0 || num(v) > 65535) {
            throw new IllegalArgumentException("port must be a whole number from 0 to 65535 (0 turns the web toggle off).");
        }
        return (int) num(v);
    }

    /**
     * Where updates come from: the server's origin, like http://192.168.1.20:8800. Null (updates off) when unset or empty.
     * No path: the server serves /manifest.json, /aaa-daemon.jar and /config.json from its root.
     */
    public static String updateUrl(Map<String, Object> config) {
        Object v = config.get("updateUrl");
        if (v == null) return null;
        if (!(v instanceof String)) throw new IllegalArgumentException("updateUrl must be text like http://192.168.1.20:8800.");
        String s = ((String) v).trim();
        while (s.endsWith("/")) s = s.substring(0, s.length() - 1);
        if (s.isEmpty()) return null;
        if (!s.matches("https?://[^/\\s?#]+")) {
            throw new IllegalArgumentException("updateUrl must look like http://192.168.1.20:8800 (scheme, host and port, no path).");
        }
        return s;
    }

    /** The file holding the shared update token: updateTokenFile (relative to the config's folder), else update-token beside the config. */
    public static String updateTokenFile(Map<String, Object> config, File dir) {
        Object v = config.get("updateTokenFile");
        if (v instanceof String && !((String) v).trim().isEmpty()) {
            File f = new File(((String) v).trim());
            return (f.isAbsolute() ? f : new File(dir, f.getPath())).getPath();
        }
        return new File(dir, "update-token").getPath();
    }

    /** The checks aaa/walk.py makes before it walks a mode's steps. */
    public static void checkSteps(String mode, Map<String, Object> config) {
        appPackage(config);
        port(config, null);
        idleProbe(config);
        volumeToggle(config);
        updateUrl(config);
        for (Map<String, Object> step : steps(config)) {
            try {
                searchBox(step);
            } catch (IllegalArgumentException e) {
                throw new IllegalArgumentException(step.get("name") + " " + e.getMessage());
            }
        }
        if (config.get("idle") instanceof Map) {
            try {
                searchBox(map(config.get("idle")));
            } catch (IllegalArgumentException e) {
                throw new IllegalArgumentException(mode + " idle " + e.getMessage());
            }
        }
        List<Map<String, Object>> steps = steps(config);
        if (steps.isEmpty()) {
            throw new IllegalArgumentException(mode + " has no steps. The daemon runs step modes (like f); pace/rules modes (like aa) still run from Python.");
        }
        Set<String> names = new HashSet<>();
        int zones = 0;
        for (Map<String, Object> step : steps) {
            Object name = step.get("name");
            if (!(name instanceof String) || ((String) name).isEmpty()) throw new IllegalArgumentException(mode + " has a step with no name.");
            if (!names.add((String) name)) throw new IllegalArgumentException(mode + " step names must be unique.");
            Object kind = step.get("type");
            if ("zone".equals(kind)) zones++;
            else if ("tap".equals(kind)) {
                if (!(step.get("stepIdentifier") instanceof String) || ((String) step.get("stepIdentifier")).isEmpty()) {
                    throw new IllegalArgumentException(name + " needs a stepIdentifier.");
                }
            } else throw new IllegalArgumentException(name + " has unknown type '" + kind + "'.");
            if (step.containsKey("tapX") != step.containsKey("tapY")) throw new IllegalArgumentException(name + " needs both tapX and tapY.");
        }
        if (zones > 1) throw new IllegalArgumentException(mode + " can have one zone step.");
        if (!config.containsKey("defaultTapX") || !config.containsKey("defaultTapY")) {
            for (Map<String, Object> step : steps) {
                if (!step.containsKey("tapX") || !step.containsKey("tapY")) throw new IllegalArgumentException(mode + " needs defaultTapX and defaultTapY.");
            }
        }
        Object idle = config.get("idle");
        if (idle instanceof Map) {
            Object condition = map(idle).get("condition");
            if (condition != null && conditionKind(condition) == null) {
                throw new IllegalArgumentException(mode + " idle condition must be [\"state\", \"=\", \"running\"] or [\"notOnScreen\", \"image.png\"].");
            }
            if (!map(idle).isEmpty() && !map(idle).containsKey("x") && !config.containsKey("defaultTapX")) {
                throw new IllegalArgumentException(mode + " idle needs x and y, or defaultTapX and defaultTapY.");
            }
        }
    }

    /** "state", "onScreen" or "notOnScreen" for a supported condition, else null. */
    public static String conditionKind(Object condition) {
        if (!(condition instanceof List)) return null;
        List<Object> c = list(condition);
        if (c.size() == 3 && "state".equals(c.get(0)) && "=".equals(c.get(1))) return "state";
        if (c.size() == 2 && ("onScreen".equals(c.get(0)) || "notOnScreen".equals(c.get(0))) && c.get(1) instanceof String && !((String) c.get(1)).isEmpty()) {
            return (String) c.get(0);
        }
        return null;
    }

    /** {min, max} seconds for a press. spec is {min, max}, or a number with optional jitter +/-. */
    public static double[] pressRange(Object spec, Object jitter) {
        if (spec == null) return DEFAULT_HOLD.clone();
        double low, high;
        try {
            if (spec instanceof Map) {
                Map<String, Object> m = map(spec);
                low = m.containsKey("min") ? toDouble(m.get("min")) : DEFAULT_HOLD[0];
                high = m.containsKey("max") ? toDouble(m.get("max")) : DEFAULT_HOLD[1];
            } else {
                double center = toDouble(spec);
                double spread = Math.abs(jitter == null ? 0 : toDouble(jitter));
                low = center - spread;
                high = center + spread;
            }
        } catch (RuntimeException e) {
            throw new IllegalArgumentException("pressDuration must be seconds or {min, max}.");
        }
        if (low > high) { double t = low; low = high; high = t; }
        if (low <= 0) throw new IllegalArgumentException("pressDuration must be more than 0 seconds.");
        return new double[] {low, high};
    }

    private static double toDouble(Object o) {
        if (isNum(o)) return num(o);
        if (o instanceof String) return Double.parseDouble(((String) o).trim());
        throw new IllegalArgumentException("not a number");
    }

    // Small typed helpers over parsed JSON.

    public static List<Map<String, Object>> steps(Map<String, Object> config) {
        List<Map<String, Object>> out = new ArrayList<>();
        if (config.get("steps") instanceof List) {
            for (Object o : list(config.get("steps"))) {
                if (!(o instanceof Map)) throw new IllegalArgumentException("steps must be objects.");
                out.add(map(o));
            }
        }
        return out;
    }

    public static boolean isNum(Object o) {
        return o instanceof Number;
    }

    public static double num(Object o) {
        return ((Number) o).doubleValue();
    }

    public static double num(Object o, double fallback) {
        return isNum(o) ? num(o) : fallback;
    }

    @SuppressWarnings("unchecked")
    public static Map<String, Object> map(Object o) {
        return (Map<String, Object>) o;
    }

    @SuppressWarnings("unchecked")
    public static List<Object> list(Object o) {
        return (List<Object>) o;
    }

    public static Object deepCopy(Object o) {
        if (o instanceof Map) {
            Map<String, Object> out = new LinkedHashMap<>();
            for (Map.Entry<String, Object> e : map(o).entrySet()) out.put(e.getKey(), deepCopy(e.getValue()));
            return out;
        }
        if (o instanceof List) {
            List<Object> out = new ArrayList<>();
            for (Object v : list(o)) out.add(deepCopy(v));
            return out;
        }
        return o;
    }
}
