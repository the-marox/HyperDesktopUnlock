/*
 * HyperDesktop Unlock
 * Copyright (c) 2026 Maurizio Laschi (the-marox)
 * SPDX-License-Identifier: MIT
 */
package io.maurizio.hyperdesktop;

import android.app.ActivityManager;
import android.content.Context;
import android.graphics.Insets;
import android.graphics.Rect;
import android.hardware.display.DisplayManager;
import android.view.Display;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.view.WindowMetrics;

import java.util.HashMap;
import java.util.Map;

import de.robv.android.xposed.XposedHelpers;

/**
 * Comandi per le finestre delle app sul monitor (1.14.0), dal system_server.
 *
 * Sul monitor la cornice delle finestre di HyperOS (tre puntini, maniglia, bordi)
 * non risponde al mouse, ma il sistema accetta senza problemi nuove posizioni e
 * dimensioni del task (prove di dicembre 2026). Questi comandi fanno quello che la
 * cornice non permette, sulla finestra in primo piano del monitor:
 *
 *   SNAP_LEFT / SNAP_RIGHT   finestra nella meta' sinistra / destra
 *   MAXIMIZE                 a tutto schermo (ricorda la finestra di prima)
 *   RESTORE                  da tutto schermo torna in finestra; gia' in finestra: al centro
 *
 * Si applicano con una WindowContainerTransaction (setWindowingMode + setBounds),
 * la stessa operazione che usa SystemUI quando la finestra si trascina col dito.
 * Le chiamano le scorciatoie da tastiera (DesktopShortcuts: Win+frecce).
 */
final class FreeformWindows {

    enum Cmd { SNAP_LEFT, SNAP_RIGHT, MAXIMIZE, RESTORE }

    /**
     * Scala con cui HyperOS disegna le finestre libere (vedi WindowGeometry). Sul
     * monitor FreeformLaunch.hookScale la porta a 1.
     */
    static volatile float lastScale = 1f;
    /** Altezza della barra di stato del monitor, in pixel (0 se sconosciuta). */
    static volatile int topInset = 0;
    /**
     * Spazio per la cornice di HyperOS, che e' disegnata FUORI dai limiti del task: la
     * barra con i tre puntini sopra, la maniglia sotto. Nel primo test (1.14.0-test1)
     * con la finestra a y=140 i tre puntini finivano sotto la barra di stato (centro a
     * y~60 su 4K a 320 dpi: barra alta ~80 dp). In dp, convertiti con la densita' del monitor.
     */
    static final int CAPTION_TOP_DP = 80, CAPTION_BOTTOM_DP = 32;
    static volatile int captionTop = 0, captionBottom = 0;

    /** Area utile per le finestre: {top, bottom} sotto barra di stato e cornice. */
    static int[] usableArea(int dh) {
        int top = topInset + captionTop;
        int bottom = Math.max(top + WindowGeometry.MIN_SIDE, dh - captionBottom);
        return new int[] { top, bottom };
    }

    /** Ultima finestra visibile di ogni task prima di "a tutto schermo". */
    private static final Map<Integer, int[]> beforeMax = new HashMap<>();

    /** Thread di AltTabHooks.handler(). */
    static void perform(Cmd cmd, int displayId) {
        if (displayId <= 0) return;
        ActivityManager.RunningTaskInfo t = AltTabHooks.topTaskInfo(displayId);
        if (t == null) { XLog.i("[windows] " + cmd + ": nessuna app sul display " + displayId); return; }
        Object token = XposedHelpers.getObjectField(t, "token");
        if (token == null) { XLog.i("[windows] " + cmd + ": task " + t.taskId + " senza token"); return; }

        Rect disp = displayRect(displayId);
        if (disp == null) return;
        refreshInset(displayId);
        int[] area = usableArea(disp.height());
        int dw = disp.width(), top = area[0], dh = area[1];
        float scale = free(t) ? taskScale(t.taskId) : 1f;

        Object wc = XposedHelpers.getObjectField(XposedHelpers.getObjectField(t, "configuration"), "windowConfiguration");
        int mode = (Integer) XposedHelpers.callMethod(wc, "getWindowingMode");
        Rect cur = (Rect) XposedHelpers.callMethod(wc, "getBounds");
        boolean free = mode == FreeformLaunch.WINDOWING_MODE_FREEFORM;
        int[] curVisible = free && cur != null && !cur.isEmpty()
                ? WindowGeometry.visibleOf(new int[] { cur.left, cur.top, cur.right, cur.bottom }, scale) : null;

        int[] visible;
        switch (cmd) {
            case SNAP_LEFT:  visible = WindowGeometry.half(true,  dw, dh, top); break;
            case SNAP_RIGHT: visible = WindowGeometry.half(false, dw, dh, top); break;
            case MAXIMIZE:
                if (curVisible != null) beforeMax.put(t.taskId, curVisible);
                apply(token, FreeformLaunch.WINDOWING_MODE_FULLSCREEN, null);
                XLog.i("[windows] task " + t.taskId + " a tutto schermo");
                return;
            case RESTORE:
            default:
                if (free && curVisible != null) visible = WindowGeometry.centerVisible(curVisible, dw, dh, top);
                else {
                    int[] old = beforeMax.remove(t.taskId);
                    visible = old != null ? old : WindowGeometry.defaultVisible(dw, dh, top);
                }
        }
        // La finestra si mette sempre a scala 1: i limiti logici sono quelli visibili.
        int[] l = WindowGeometry.logicalFor(visible, 1f);
        apply(token, FreeformLaunch.WINDOWING_MODE_FREEFORM, new Rect(l[0], l[1], l[2], l[3]));
        setTaskScale(t.taskId, 1f);
        XLog.i("[windows] " + cmd + ": task " + t.taskId + " modo " + mode + " " + cur + " -> "
                + new Rect(l[0], l[1], l[2], l[3]) + " (display " + dw + "x" + disp.height() + ", area " + top + ".." + dh + ", scala " + scale + ")");
    }

    private static boolean free(ActivityManager.RunningTaskInfo t) {
        try {
            Object wc = XposedHelpers.getObjectField(XposedHelpers.getObjectField(t, "configuration"), "windowConfiguration");
            return (Integer) XposedHelpers.callMethod(wc, "getWindowingMode") == FreeformLaunch.WINDOWING_MODE_FREEFORM;
        } catch (Throwable e) { return false; }
    }

    // ------------------------------------------------------------------
    // scala di HyperOS del task (MiuiFreeFormActivityStack.mFreeFormScale)
    // ------------------------------------------------------------------
    /**
     * HyperOS ridimensiona le finestre libere cambiando la SCALA, non i limiti (prova
     * del test 2: dall'angolo 0.7 -> 0.496 con limiti invariati). Per mettere la finestra
     * visibile dove serve leggiamo la scala attuale e, dopo lo spostamento, la riportiamo
     * a 1 (Task.setMiuiFreeformScale, sotto il lock del WindowManager).
     */
    private static float taskScale(int taskId) {
        try {
            Object task = task(taskId);
            if (task == null) return 1f;
            Object mffms = XposedHelpers.getObjectField(XposedHelpers.getObjectField(task, "mAtmService"), "mMiuiFreeFormManagerService");
            int root = (Integer) XposedHelpers.callMethod(task, "getRootTaskId");
            Object v = XposedHelpers.callMethod(mffms, "getFreeformScale", root);
            if (v instanceof Float) return WindowGeometry.sane((Float) v);
        } catch (Throwable e) { XLog.e("[windows] scala del task " + taskId + " non letta", e); }
        return 1f;
    }

    private static void setTaskScale(int taskId, float scale) {
        try {
            Object wms = wms();
            synchronized (XposedHelpers.getObjectField(wms, "mGlobalLock")) {
                Object task = XposedHelpers.callMethod(XposedHelpers.getObjectField(wms, "mRoot"), "anyTaskForId", taskId);
                if (task != null) XposedHelpers.callMethod(task, "setMiuiFreeformScale", scale);
            }
        } catch (Throwable e) { XLog.e("[windows] scala del task " + taskId + " non impostata", e); }
    }

    private static Object task(int taskId) {
        Object wms = wms();
        synchronized (XposedHelpers.getObjectField(wms, "mGlobalLock")) {
            return XposedHelpers.callMethod(XposedHelpers.getObjectField(wms, "mRoot"), "anyTaskForId", taskId);
        }
    }

    private static Object wms() {
        return XposedHelpers.callStaticMethod(XposedHelpers.findClass("android.os.ServiceManager", null), "getService", "window");
    }

    private static void apply(Object token, int mode, Rect bounds) {
        Object wct = XposedHelpers.newInstance(
                XposedHelpers.findClass("android.window.WindowContainerTransaction", null));
        XposedHelpers.callMethod(wct, "setWindowingMode", token, mode);
        if (bounds != null) XposedHelpers.callMethod(wct, "setBounds", token, bounds);
        Object atm = XposedHelpers.callStaticMethod(
                XposedHelpers.findClass("android.app.ActivityTaskManager", null), "getService");
        Object woc = XposedHelpers.callMethod(atm, "getWindowOrganizerController");
        XposedHelpers.callMethod(woc, "applyTransaction", wct);
    }

    private static Rect displayRect(int displayId) {
        Context ctx = AltTabHooks.systemContext();
        if (ctx == null) return null;
        Display d = ctx.getSystemService(DisplayManager.class).getDisplay(displayId);
        if (d == null) return null;
        android.graphics.Point p = new android.graphics.Point();
        d.getRealSize(p);
        return new Rect(0, 0, p.x, p.y);
    }

    /**
     * Barra di stato del monitor: le finestre si mettono sotto, cosi' la cornice di
     * HyperOS (tre puntini in alto) resta visibile. Prima dal WindowState della barra
     * (DisplayPolicy.getStatusBar, dentro system_server), poi dalle WindowMetrics.
     */
    private static void refreshInset(int displayId) {
        int top = -1;
        String how = "";
        try {
            Object wms = XposedHelpers.callStaticMethod(
                    XposedHelpers.findClass("android.os.ServiceManager", null), "getService", "window");
            Object root = XposedHelpers.getObjectField(wms, "mRoot");
            Object dc = XposedHelpers.callMethod(root, "getDisplayContent", displayId);
            Object bar = dc != null ? XposedHelpers.callMethod(XposedHelpers.callMethod(dc, "getDisplayPolicy"), "getStatusBar") : null;
            if (bar != null) {
                Rect f = (Rect) XposedHelpers.callMethod(bar, "getFrame");
                if (f != null && f.top <= 0 && f.height() > 0 && f.height() < 400) { top = f.bottom; how = "barra"; }
            }
        } catch (Throwable t) { XLog.e("[windows] barra di stato da DisplayPolicy non letta", t); }
        if (top < 0) {
            try {
                Context ctx = AltTabHooks.systemContext();
                Display d = ctx.getSystemService(DisplayManager.class).getDisplay(displayId);
                if (d != null) {
                    WindowManager wm = ctx.createDisplayContext(d).getSystemService(WindowManager.class);
                    WindowMetrics m = wm.getMaximumWindowMetrics();
                    Insets i = m.getWindowInsets().getInsetsIgnoringVisibility(WindowInsets.Type.statusBars());
                    top = Math.max(0, i.top); how = "metriche";
                }
            } catch (Throwable t) { XLog.e("[windows] lettura barra di stato fallita", t); }
        }
        if (top >= 0 && top != topInset) XLog.i("[windows] barra di stato del monitor: " + top + " px (" + how + ")");
        if (top >= 0) topInset = top;
        try {
            Context ctx = AltTabHooks.systemContext();
            Display d = ctx.getSystemService(DisplayManager.class).getDisplay(displayId);
            android.util.DisplayMetrics dm = new android.util.DisplayMetrics();
            if (d != null) d.getMetrics(dm);
            float density = dm.densityDpi > 0 ? dm.densityDpi / 160f : 2f;
            int ct = Math.round(CAPTION_TOP_DP * density), cb = Math.round(CAPTION_BOTTOM_DP * density);
            if (ct != captionTop) XLog.i("[windows] spazio per la cornice: " + ct + " px sopra, " + cb + " sotto (" + dm.densityDpi + " dpi)");
            captionTop = ct; captionBottom = cb;
        } catch (Throwable t) { XLog.e("[windows] densita' del monitor non letta", t); }
    }

    /** Al collegamento e quando cambiano le impostazioni (thread handler). */
    static void refresh(int displayId) {
        if (displayId <= 0) return;
        refreshInset(displayId);
    }

    private FreeformWindows() {}
}
