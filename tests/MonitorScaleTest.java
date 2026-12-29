package io.maurizio.hyperdesktop;

/**
 * Test JVM standalone per {@code MonitorScale} (fattore di scala -> dpi).
 * Exit code 0 = tutte le asserzioni passate, 1 = fallimento.
 */
public final class MonitorScaleTest {

    private static int checks, failures;

    public static void main(String[] args) {
        eq(MonitorScale.dpiFor("1"), 160, "1x");
        eq(MonitorScale.dpiFor("1.25"), 200, "1.25x");
        eq(MonitorScale.dpiFor("1.33"), 213, "1.33x = 4/3");
        eq(MonitorScale.dpiFor("1.5"), 240, "1.5x");
        eq(MonitorScale.dpiFor("1.67"), 267, "1.67x = 5/3");
        eq(MonitorScale.dpiFor("2"), 320, "2x");
        eq(MonitorScale.dpiFor("2.25"), 360, "2.25x");
        eq(MonitorScale.dpiFor("4"), 640, "4x");
        eq(MonitorScale.dpiFor(" 1,5x "), 240, "virgola, spazi e x");
        eq(MonitorScale.dpiFor(""), -1, "vuoto");
        eq(MonitorScale.dpiFor(null), -1, "null");
        eq(MonitorScale.dpiFor("abc"), -1, "illeggibile");
        eq(MonitorScale.dpiFor("0"), -1, "zero");
        eq(MonitorScale.dpiFor("-2"), -1, "negativo");
        eq(MonitorScale.dpiFor("0.5"), -1, "sotto il minimo (80 dpi)");
        eq(MonitorScale.dpiFor("6"), -1, "sopra il massimo (960 dpi)");
        eq(MonitorScale.dpiFor("NaN"), -1, "NaN");
        for (String f : MonitorScale.FACTORS) {
            int d = MonitorScale.dpiFor(f);
            check(d >= MonitorScale.MIN_DPI && d <= MonitorScale.MAX_DPI, "fattore offerto valido: " + f);
        }
        check("1.25x (200 dpi)".equals(MonitorScale.label("1.25")), "etichetta");

        System.out.println("MonitorScaleTest: " + checks + " checks, " + failures + " failures");
        System.exit(failures == 0 ? 0 : 1);
    }

    private static void eq(int got, int want, String what) {
        check(got == want, what + " (got " + got + ", want " + want + ")");
    }

    private static void check(boolean ok, String what) {
        checks++;
        if (!ok) { failures++; System.out.println("FAIL: " + what); }
    }
}
