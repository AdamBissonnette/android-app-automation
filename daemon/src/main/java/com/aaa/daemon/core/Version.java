package com.aaa.daemon.core;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.List;

/** Build versions such as 20261213.164100 or 1.2.3. Numbers compare as numbers, so 1.10 is newer than 1.9. */
public final class Version {
    private Version() {}

    /** Letters, digits, dots, dashes and underscores; starts with a letter or digit; at most 64 characters. */
    public static boolean valid(String v) {
        return v != null && v.matches("[0-9A-Za-z][0-9A-Za-z._-]{0,63}");
    }

    /**
     * -1, 0 or 1. Segments are split on anything that is not a letter or digit. Two numbers compare as numbers, two
     * words as text, and a number is newer than a word (so 1.0 is newer than 1.0-beta). A missing segment counts as 0.
     */
    public static int compare(String a, String b) {
        List<String> x = split(a), y = split(b);
        for (int i = 0; i < Math.max(x.size(), y.size()); i++) {
            String p = i < x.size() ? x.get(i) : "0", q = i < y.size() ? y.get(i) : "0";
            boolean pn = isNum(p), qn = isNum(q);
            int c;
            if (pn && qn) c = new BigInteger(p).compareTo(new BigInteger(q));
            else if (pn) c = 1;
            else if (qn) c = -1;
            else c = p.compareToIgnoreCase(q);
            if (c != 0) return Integer.signum(c);
        }
        return 0;
    }

    private static boolean isNum(String s) { return s.matches("[0-9]+"); }

    private static List<String> split(String v) {
        List<String> out = new ArrayList<>();
        if (v == null) return out;
        for (String s : v.trim().split("[^0-9A-Za-z]+")) if (!s.isEmpty()) out.add(s);
        return out;
    }
}
