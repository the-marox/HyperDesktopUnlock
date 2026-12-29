package io.maurizio.hyperdesktop;

/**
 * Fattore di scala del monitor (1.25x, 1.33x, ...) convertito in densita'.
 *
 * Convenzione Android: 1x = 160 dpi (mdpi), quindi dpi = 160 x fattore
 * (1.5x = 240, 2x = 320, ...). Il fattore e' salvato come testo ("1.25");
 * se e' impostato vale al posto del campo densita'.
 *
 * Nessun import Android: testato su JVM (tests/MonitorScaleTest.java).
 */
final class MonitorScale {
    private MonitorScale() {}

    static final int BASE_DPI = 160;
    static final int MIN_DPI  = 100;   // come Prefs.DENSITY_MIN
    static final int MAX_DPI  = 800;   // come Prefs.DENSITY_MAX

    /** Fattori offerti nelle impostazioni, come vengono salvati. */
    static final String[] FACTORS = {
        "1", "1.25", "1.33", "1.5", "1.67", "1.75", "2", "2.25", "2.5", "2.75", "3", "3.5", "4"
    };

    /** Densita' per un fattore salvato; -1 se vuoto, illeggibile o fuori intervallo. */
    static int dpiFor(String factor) {
        if (factor == null) return -1;
        String s = factor.trim().replace(',', '.');
        if (s.endsWith("x") || s.endsWith("X")) s = s.substring(0, s.length() - 1).trim();
        if (s.isEmpty()) return -1;
        double f;
        try { f = Double.parseDouble(s); } catch (NumberFormatException e) { return -1; }
        if (Double.isNaN(f) || Double.isInfinite(f) || f <= 0) return -1;
        // 1.33 e 1.67 sono 4/3 e 5/3 arrotondati: si usa la frazione esatta
        if (Math.abs(f - 1.33) < 0.005) f = 4.0 / 3;
        else if (Math.abs(f - 1.67) < 0.005) f = 5.0 / 3;
        int dpi = (int) Math.round(BASE_DPI * f);
        return (dpi >= MIN_DPI && dpi <= MAX_DPI) ? dpi : -1;
    }

    /** Etichetta del menu, es. "1.25x (200 dpi)". */
    static String label(String factor) {
        return factor + "x (" + dpiFor(factor) + " dpi)";
    }
}
