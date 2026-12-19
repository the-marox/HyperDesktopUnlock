package io.maurizio.hyperdesktop;

import java.util.Arrays;

/**
 * Standalone test for {@code WindowGeometry} (plain JDK, no JUnit, no Android).
 * Numbers from the December 2026 tests on the Xiaomi 15: 3840x2160 monitor,
 * HyperOS freeform scale 0.7 (logical frame 1200x1920 drawn as 840x1344).
 * Exit code 0 = passed, 1 = failed.
 */
public final class WindowGeometryTest {

    private static int checks;

    public static void main(String[] a) {
        try {
            run();
            System.out.println("WindowGeometryTest: " + checks + " checks passed");
        } catch (Throwable t) {
            t.printStackTrace();
            System.exit(1);
        }
    }

    private static void run() {
        // scale observed on device: visible = 70% of logical, anchored top-left
        eq(new int[] {218, 587, 1058, 1931}, WindowGeometry.visibleOf(new int[] {218, 587, 1418, 2507}, 0.7f));
        eq(new int[] {218, 587, 1418, 2507}, WindowGeometry.logicalFor(new int[] {218, 587, 1058, 1931}, 0.7f));
        // scale 1: identity
        int[] r = {10, 20, 300, 400};
        eq(r, WindowGeometry.logicalFor(r, 1f));
        eq(r, WindowGeometry.visibleOf(r, 1f));
        // insane scales fall back to 1
        eq(r, WindowGeometry.logicalFor(r, 0f));
        eq(r, WindowGeometry.logicalFor(r, 1.5f));
        eq(r, WindowGeometry.logicalFor(r, Float.NaN));

        // halves below a 140 px status bar
        eq(new int[] {0, 140, 1920, 2160}, WindowGeometry.half(true, 3840, 2160, 140));
        eq(new int[] {1920, 140, 3840, 2160}, WindowGeometry.half(false, 3840, 2160, 140));
        // maximized window: the whole usable area below the status bar
        eq(new int[] {0, 140, 3840, 2160}, WindowGeometry.full(3840, 2160, 140));
        check(WindowGeometry.near(new int[] {0, 140, 1920, 2160}, new int[] {3, 136, 1920, 2164}, 8), "near within 8 px");
        check(!WindowGeometry.near(new int[] {0, 140, 1920, 2160}, new int[] {0, 140, 1940, 2160}, 8), "not near at 20 px");
        check(!WindowGeometry.near(null, new int[] {0, 0, 1, 1}, 8), "near null");
        // round trip: the visible half stays the half whatever the scale
        int[] right = WindowGeometry.half(false, 3840, 2160, 140);
        eq(right, WindowGeometry.visibleOf(WindowGeometry.logicalFor(right, 0.7f), 0.7f));

        // centring the visible window (the "Centra" fix): centre at (1920, 1150)
        int[] c = WindowGeometry.centerVisible(new int[] {218, 587, 1058, 1931}, 3840, 2160, 140);
        eq(new int[] {1500, 478, 2340, 1822}, c);
        check(c[2] - c[0] == 840 && c[3] - c[1] == 1344, "centre keeps size");

        // default window: 60% x 75% of the usable area, centred, inside the monitor
        int[] d = WindowGeometry.defaultVisible(3840, 2160, 140);
        eq(new int[] {768, 392, 3072, 1907}, d);
        check(d[0] >= 0 && d[1] >= 140 && d[2] <= 3840 && d[3] <= 2160, "default inside the usable area");
        // tiny display: minimum side, clamped to the display
        int[] t = WindowGeometry.defaultVisible(150, 150, 0);
        check(t[0] == 0 && t[2] == 150 && t[1] == 0 && t[3] == 150, "tiny display clamped " + Arrays.toString(t));

        check(WindowGeometry.isEmpty(null), "null empty");
        check(WindowGeometry.isEmpty(new int[] {5, 5, 5, 10}), "zero width empty");
        check(!WindowGeometry.isEmpty(r), "non empty");
    }

    private static void eq(int[] want, int[] got) {
        check(Arrays.equals(want, got), "want " + Arrays.toString(want) + " got " + Arrays.toString(got));
    }

    private static void check(boolean ok, String what) {
        checks++;
        if (!ok) throw new AssertionError(what);
    }
}
