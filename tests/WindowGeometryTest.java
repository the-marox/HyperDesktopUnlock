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

        // quarters of the usable area (top 300, bottom 2096 on the 4K monitor)
        eq(new int[] {0, 300, 1920, 1198}, WindowGeometry.quarter(true, true, 3840, 2096, 300));
        eq(new int[] {1920, 1198, 3840, 2096}, WindowGeometry.quarter(false, false, 3840, 2096, 300));

        // free resize: bottom-right corner follows the pointer
        int[] w = {768, 392, 3072, 1907};
        int br = WindowGeometry.EDGE_RIGHT | WindowGeometry.EDGE_BOTTOM;
        eq(new int[] {768, 392, 3272, 1707}, WindowGeometry.resized(w, br, 200, -200, 3840, 2096, 300, 200));
        // left edge only: height unchanged, width grows to the left
        eq(new int[] {568, 392, 3072, 1907}, WindowGeometry.resized(w, WindowGeometry.EDGE_LEFT, -200, 500, 3840, 2096, 300, 200));
        // clamped to the display and to the minimum side
        eq(new int[] {768, 392, 3840, 2096}, WindowGeometry.resized(w, br, 5000, 5000, 3840, 2096, 300, 200));
        eq(new int[] {768, 392, 968, 592}, WindowGeometry.resized(w, br, -5000, -5000, 3840, 2096, 300, 200));
        eq(new int[] {0, 392, 3072, 1907}, WindowGeometry.resized(w, WindowGeometry.EDGE_LEFT, -5000, 0, 3840, 2096, 300, 200));
        eq(new int[] {2872, 392, 3072, 1907}, WindowGeometry.resized(w, WindowGeometry.EDGE_LEFT, 5000, 0, 3840, 2096, 300, 200));

        // edges under the pointer (16 px outside, 8 inside, handle 120 px each side of the centre)
        check(WindowGeometry.edgesAt(w, 760, 1000, 16, 8, 120) == WindowGeometry.EDGE_LEFT, "left edge");
        check(WindowGeometry.edgesAt(w, 3080, 1000, 16, 8, 120) == WindowGeometry.EDGE_RIGHT, "right edge");
        check(WindowGeometry.edgesAt(w, 1200, 1910, 16, 8, 120) == WindowGeometry.EDGE_BOTTOM, "bottom edge");
        check(WindowGeometry.edgesAt(w, 1920, 1910, 16, 8, 120) == 0, "bottom handle left to HyperOS");
        check(WindowGeometry.edgesAt(w, 3075, 1912, 16, 8, 120) == br, "bottom-right corner");
        check(WindowGeometry.edgesAt(w, 2000, 1000, 16, 8, 120) == 0, "inside the window");
        check(WindowGeometry.edgesAt(w, 700, 1000, 16, 8, 120) == 0, "too far left");
        check(WindowGeometry.edgesAt(w, 760, 380, 16, 8, 120) == 0, "above the window (move bar)");

        // drag-to-edge snapping
        check(WindowGeometry.snapZone(2, 1200, 3840, 2096, 300, 8) == WindowGeometry.SNAP_LEFT, "left half");
        check(WindowGeometry.snapZone(3838, 1200, 3840, 2096, 300, 8) == WindowGeometry.SNAP_RIGHT, "right half");
        check(WindowGeometry.snapZone(0, 350, 3840, 2096, 300, 8) == WindowGeometry.SNAP_TOP_LEFT, "top-left quarter");
        check(WindowGeometry.snapZone(3839, 2050, 3840, 2096, 300, 8) == WindowGeometry.SNAP_BOTTOM_RIGHT, "bottom-right quarter");
        check(WindowGeometry.snapZone(1900, 1200, 3840, 2096, 300, 8) == WindowGeometry.SNAP_NONE, "middle: no snap");
        check(WindowGeometry.snapZone(0, 100, 3840, 2096, 300, 8) == WindowGeometry.SNAP_NONE, "status bar: HyperOS full screen");
        eq(WindowGeometry.half(false, 3840, 2096, 300), WindowGeometry.snapRect(WindowGeometry.SNAP_RIGHT, 3840, 2096, 300));
        // dock bounds computed with the phone's screen (1200x2670) for a 4K monitor
        eq(new int[] {768, 299, 3072, 1748}, WindowGeometry.fromPhone(new int[] {240, 369, 960, 2161}, 1200, 2670, 3840, 2160));
        // same with the phone in landscape, and left/right halves
        eq(new int[] {768, 299, 3072, 1748}, WindowGeometry.fromPhone(new int[] {534, 166, 2136, 971}, 1200, 2670, 3840, 2160));
        eq(new int[] {0, 113, 1920, 2042}, WindowGeometry.fromPhone(new int[] {0, 140, 600, 2524}, 1200, 2670, 3840, 2160));
        eq(new int[] {1920, 113, 3840, 2042}, WindowGeometry.fromPhone(new int[] {600, 140, 1200, 2524}, 1200, 2670, 3840, 2160));
        // bounds already made for the monitor stay as they are (4K, and 1080p smaller than the phone)
        check(WindowGeometry.fromPhone(new int[] {768, 296, 3072, 1724}, 1200, 2670, 3840, 2160) == null, "4K bounds kept");
        check(WindowGeometry.fromPhone(new int[] {0, 60, 960, 1000}, 1200, 2670, 1920, 1080) == null, "1080p left half kept");
        check(WindowGeometry.fromPhone(new int[] {100, 300, 900, 1500}, 1200, 2670, 3840, 2160) == null, "unknown bounds kept");
        check(WindowGeometry.snapRect(WindowGeometry.SNAP_NONE, 3840, 2096, 300) == null, "no rect without zone");
    }

    private static void eq(int[] want, int[] got) {
        check(Arrays.equals(want, got), "want " + Arrays.toString(want) + " got " + Arrays.toString(got));
    }

    private static void check(boolean ok, String what) {
        checks++;
        if (!ok) throw new AssertionError(what);
    }
}
