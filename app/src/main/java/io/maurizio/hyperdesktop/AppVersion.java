/*
 * HyperDesktop Unlock
 * Copyright (c) 2026 Maurizio Laschi (the-marox)
 * SPDX-License-Identifier: MIT
 */
package io.maurizio.hyperdesktop;

/**
 * Confronto tra versioni/tag delle release ("1.14.0", "v1.14.1-test2").
 * Logica pura, senza Android: testata in tests/AppVersionTest.java.
 *
 * Regole: si confrontano i numeri (major.minor.patch...); a parita', la stabile
 * e' piu' recente delle sue build di test (1.14.1 > 1.14.1-test9) e le build di
 * test si ordinano per numero (test11 > test9, non in ordine alfabetico).
 */
final class AppVersion {

    private AppVersion() {}

    /** >0 se a e' piu' recente di b, <0 se piu' vecchia, 0 se uguali. */
    static int compare(String a, String b) {
        int[] x = numbers(a), y = numbers(b);
        for (int i = 0; i < Math.max(x.length, y.length); i++) {
            int xi = i < x.length ? x[i] : 0, yi = i < y.length ? y[i] : 0;
            if (xi != yi) return Integer.compare(xi, yi);
        }
        boolean px = isPreRelease(a), py = isPreRelease(b);
        if (px != py) return px ? -1 : 1;   // la stabile vince sulle sue build di test
        if (!px) return 0;
        return Integer.compare(suffixNumber(a), suffixNumber(b));
    }

    static boolean isNewer(String candidate, String current) {
        return compare(candidate, current) > 0;
    }

    /** "v1.14.1-test2" -> true; "v1.14.1" -> false. */
    static boolean isPreRelease(String s) {
        return core(s).length() < strip(s).length();
    }

    private static String strip(String s) {
        if (s == null) return "";
        s = s.trim();
        if (s.startsWith("v") || s.startsWith("V")) s = s.substring(1);
        return s;
    }

    /** Parte numerica iniziale: "1.14.1-test2" -> "1.14.1". */
    private static String core(String s) {
        s = strip(s);
        int i = 0;
        while (i < s.length()) {
            char c = s.charAt(i);
            if ((c >= '0' && c <= '9') || c == '.') i++;
            else break;
        }
        return s.substring(0, i);
    }

    private static int[] numbers(String s) {
        String c = core(s);
        if (c.isEmpty()) return new int[0];
        String[] parts = c.split("\\.");
        int[] out = new int[parts.length];
        for (int i = 0; i < parts.length; i++) {
            try { out[i] = parts[i].isEmpty() ? 0 : Integer.parseInt(parts[i]); }
            catch (NumberFormatException e) { out[i] = Integer.MAX_VALUE; }
        }
        return out;
    }

    /** Ultimo numero nel suffisso: "-test11" -> 11; nessun numero -> 0. */
    private static int suffixNumber(String s) {
        String rest = strip(s).substring(core(s).length());
        int end = rest.length();
        while (end > 0 && !Character.isDigit(rest.charAt(end - 1))) end--;
        int start = end;
        while (start > 0 && Character.isDigit(rest.charAt(start - 1))) start--;
        if (start == end) return 0;
        try { return Integer.parseInt(rest.substring(start, end)); }
        catch (NumberFormatException e) { return Integer.MAX_VALUE; }
    }
}
