/*
 * HyperDesktop Unlock
 * Copyright (c) 2026 Maurizio Laschi (the-marox)
 * SPDX-License-Identifier: MIT
 */
package io.maurizio.hyperdesktop;

import android.graphics.PointF;
import android.graphics.Rect;
import android.hardware.display.DisplayManager;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.DisplayMetrics;
import android.view.Display;
import android.view.SurfaceControl;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;

/**
 * Ridimensionamento libero delle finestre sul monitor (SystemUI).
 *
 * HyperOS ridimensiona una finestra libera cambiando solo la SCALA: i limiti logici
 * restano quelli, l'altezza segue la larghezza (MiuiFreeformModeResizeHandler
 * .calBoundsAfterMoving) e minimo, massimo e area finale vengono dalle misure del
 * telefono (getOriFreeformScale, getScalingMaxValue, getMovableBounds sul display 0).
 * Si trascina solo dagli angoli in basso, con zone grandi quanto sul telefono.
 *
 * Sul monitor handleResize(x, y, info, puntoIniziale, azione) e' sostituito:
 * - i bordi indicati dal ctrl di HyperOS (bit 1 sinistra, 2 destra, 4 alto, 8 basso)
 *   seguono il puntatore, a scala 1, dentro l'area utile del monitor;
 * - durante il trascinamento i nuovi limiti vanno al WindowManager (al massimo ogni
 *   RESIZE_EVERY_MS) e l'app si ridisegna alla misura vera; la leash della finestra
 *   (posizione e ritaglio) la sistemiamo noi, perche' fuori da una transizione il
 *   WindowManager non la tocca (stesso problema dei Win+frecce nel test 6);
 * - al rilascio la stessa transazione di HyperOS (setBounds + scala 1, con
 *   mRootTaskDisplayAreaOrganizer.applyTransaction), la fine del ridimensionamento per
 *   la cornice, e la copia dei limiti della shell riallineata; poi toBounds agli stessi
 *   limiti, il percorso di Win+frecce che tiene in ordine animazioni e cornice.
 * Inoltre sul monitor si ridimensiona anche dai lati sinistro, destro e in basso
 * (isWithinDragResizeRegion / setCtrlType di MiuiFreeformModeTaskInfo).
 * (Codice di Miui-WindowManager-Shell.jar, OS4.0.8.0.XOCEUXM, dicembre 2026.)
 */
final class FreeformResize {

    private static final String PKG = "com.android.wm.shell.multitasking.miuifreeform.";
    private static final String HANDLER = PKG + "MiuiFreeformModeResizeHandler";
    private static final String TASK_INFO = PKG + "MiuiFreeformModeTaskInfo";
    /** Tipo di animazione "ridimensionamento" di HyperOS (addRunningAnimationType). */
    private static final int ANIM_RESIZE = 3;
    private static final int ACTION_DOWN = 0, ACTION_UP = 1, ACTION_MOVE = 2;
    private static final long RESIZE_EVERY_MS = 40;
    /** Bordi sensibili sul monitor, in dp: fuori dalla finestra, dentro, e la maniglia in basso. */
    private static final int EDGE_OUT_DP = 10, EDGE_IN_DP = 4, HANDLE_GAP_DP = 60;
    /** Lato minimo, come la misura minima predefinita dei task di Android (220 dp). */
    private static final int MIN_SIDE_DP = 220;

    private static ClassLoader cl;
    private static int logged;

    /** Ridimensionamento in corso (thread principale della shell). */
    private static final class Gesture {
        int taskId, displayId, edges, min;
        int[] down, last;
        float downX, downY;
        float scale0;
        long applied;
        boolean scaleSent;
    }
    private static Gesture g;

    static void hook(ClassLoader loader) {
        cl = loader;
        int n = 0;
        Class<?> handler = XposedHelpers.findClassIfExists(HANDLER, cl);
        if (handler != null) n += XposedBridge.hookAllMethods(handler, "handleResize", new XC_MethodHook() {
            @Override protected void beforeHookedMethod(MethodHookParam p) {
                if (!ModuleState.enabled() || p.args.length < 5 || !(p.args[4] instanceof Integer)) return;
                Object info = p.args[2];
                if (info == null || displayOf(info) <= 0) return;
                try {
                    resize(p.thisObject, ((Number) p.args[0]).floatValue(), ((Number) p.args[1]).floatValue(),
                            info, (PointF) p.args[3], (Integer) p.args[4]);
                    p.setResult(null);
                } catch (Throwable t) {
                    g = null;
                    if (logged++ < 5) XLog.e("[resize] ridimensionamento libero fallito, resta quello di HyperOS", t);
                }
            }
        }).size();
        // La classe delle informazioni sulla finestra non sta nel pacchetto miuifreeform
        // (1.14.0-1.15.1: "free-resize MISSING", niente lati): la prendiamo dal terzo
        // parametro di handleResize, cosi' il pacchetto non conta.
        Class<?> info = taskInfoClass(handler);
        int edgeHooks = 0;
        if (info != null) {
            XC_MethodHook within = new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam p) {
                    if (Boolean.TRUE.equals(p.getResult()) || p.args.length < 3 || !ModuleState.enabled()) return;
                    try {
                        if (edges(p.thisObject, p.args[0], p.args[1], p.args[2]) != 0) p.setResult(true);
                    } catch (Throwable t) { if (logged++ < 5) XLog.e("[resize] bordi della finestra non controllati", t); }
                }
            };
            for (java.lang.reflect.Method m : methods(info, "isWithinDragResizeRegion")) {
                if (m.getParameterTypes().length != 3) continue;
                XposedBridge.hookMethod(m, within);
                edgeHooks++;
            }
            for (java.lang.reflect.Method m : methods(info, "setCtrlType")) {
                Class<?>[] pt = m.getParameterTypes();
                if (pt.length != 2 || pt[0] != float.class) continue;
                XposedBridge.hookMethod(m, new XC_MethodHook() {
                    @Override protected void afterHookedMethod(MethodHookParam p) {
                        if (!ModuleState.enabled()) return;
                        try {
                            int e = edges(p.thisObject, null, p.args[0], p.args[1]);
                            if (e != 0) XposedHelpers.callMethod(p.thisObject, "setCtrlType", e);
                        } catch (Throwable t) { if (logged++ < 5) XLog.e("[resize] lato del ridimensionamento non impostato", t); }
                    }
                });
                edgeHooks++;
            }
        }
        n += edgeHooks;
        XLog.i("[resize] ridimensionamento libero sul monitor: " + n + " hook ("
                + (info != null ? info.getName() : "classe delle finestre non trovata") + ", " + edgeHooks + " per i lati)");
        Diag.mark("free-resize", n >= 3);
    }

    /** Classe MiuiFreeformModeTaskInfo: terzo parametro di handleResize, o per nome. */
    private static Class<?> taskInfoClass(Class<?> handler) {
        if (handler != null) for (java.lang.reflect.Method m : handler.getDeclaredMethods()) {
            Class<?>[] pt = m.getParameterTypes();
            if (m.getName().equals("handleResize") && pt.length == 5 && pt[2].getSimpleName().equals("MiuiFreeformModeTaskInfo")) return pt[2];
        }
        return XposedHelpers.findClassIfExists(TASK_INFO, cl);
    }

    /** Metodi con quel nome nella classe e nelle sue superclassi. */
    private static java.util.List<java.lang.reflect.Method> methods(Class<?> c, String name) {
        java.util.List<java.lang.reflect.Method> out = new java.util.ArrayList<>();
        for (Class<?> k = c; k != null && k != Object.class; k = k.getSuperclass()) {
            for (java.lang.reflect.Method m : k.getDeclaredMethods()) if (m.getName().equals(name)) out.add(m);
        }
        return out;
    }

    /** Bordi sotto il puntatore per una finestra del monitor; 0 sul telefono o fuori. */
    private static int edges(Object info, Object unused, Object xo, Object yo) {
        if (!(xo instanceof Float) || !(yo instanceof Float)) return 0;
        int d = displayOf(info);
        if (d <= 0) return 0;
        int[] w = visible(info);
        float dp = density(d);
        return WindowGeometry.edgesAt(w, (Float) xo, (Float) yo, Math.round(EDGE_OUT_DP * dp),
                Math.round(EDGE_IN_DP * dp), Math.round(HANDLE_GAP_DP * dp));
    }

    private static void resize(Object handler, float x, float y, Object info, PointF downPt, int action) {
        int taskId = XposedHelpers.getIntField(XposedHelpers.callMethod(info, "getTaskInfo"), "taskId");
        try { XposedHelpers.callMethod(info, "setActionMode", action); } catch (Throwable ignored) {}
        if (action == ACTION_DOWN || g == null || g.taskId != taskId) {
            begin(info, taskId, downPt != null ? downPt.x : x, downPt != null ? downPt.y : y);
            if (action == ACTION_DOWN) return;
        }
        int[] area = FreeformWindowsUi.usableArea(g.displayId);
        if (area == null) return;
        int[] r = WindowGeometry.resized(g.down, g.edges, Math.round(x - g.downX), Math.round(y - g.downY),
                area[0], area[2], area[1], g.min);
        g.last = r;
        Rect rect = new Rect(r[0], r[1], r[2], r[3]);
        Object leash = XposedHelpers.callMethod(info, "getLeash");
        if (action == ACTION_MOVE) {
            place(leash, rect);
            long now = SystemClock.uptimeMillis();
            if (now - g.applied >= RESIZE_EVERY_MS) {
                g.applied = now;
                send(handler, info, rect, !g.scaleSent && g.scale0 != 1f);
                if (g.scale0 != 1f) g.scaleSent = true;
            }
            return;
        }
        // ACTION_UP: come onContinuousAnimationUp di HyperOS, ma con limiti liberi a scala 1
        final Gesture done = g;
        g = null;
        try {
            Object vm = XposedHelpers.getObjectField(handler, "mWindowDecorationViewModel");
            XposedHelpers.callMethod(vm, "onMiuiFreeformResizeEnd", taskId);
        } catch (Throwable t) { if (logged++ < 5) XLog.e("[resize] fine ridimensionamento per la cornice non segnalata", t); }
        send(handler, info, rect, true);
        place(leash, rect);
        realign(info, rect);
        try { XposedHelpers.callMethod(info, "removeRunningAnimationType", ANIM_RESIZE); } catch (Throwable ignored) {}
        XLog.i("[resize] task " + taskId + " " + java.util.Arrays.toString(done.down) + " -> " + rect + " (bordi " + done.edges + ", scala " + done.scale0 + " -> 1)");
        final int d = done.displayId;
        final Rect target = new Rect(rect);
        Looper looper = Looper.myLooper();
        if (looper != null) new Handler(looper).postDelayed(new Runnable() {
            @Override public void run() {
                try {
                    Object shell = XposedHelpers.callStaticMethod(XposedHelpers.findClass(FreeformWindowsUi.CONTROLLER, cl), "getInstance");
                    FreeformWindowsUi.toBounds(shell, done.taskId, d, target);
                } catch (Throwable t) { if (logged++ < 5) XLog.e("[resize] riallineamento dopo il ridimensionamento fallito", t); }
            }
        }, 150);
    }

    private static void begin(Object info, int taskId, float downX, float downY) {
        Gesture n = new Gesture();
        n.taskId = taskId;
        n.displayId = displayOf(info);
        n.min = Math.round(MIN_SIDE_DP * density(n.displayId));
        n.scale0 = scale(info);
        n.down = visible(info);
        int ctrl = 0;
        try { ctrl = (Integer) XposedHelpers.callMethod(info, "getCtrlType"); } catch (Throwable ignored) {}
        n.edges = ctrl & (WindowGeometry.EDGE_LEFT | WindowGeometry.EDGE_RIGHT | WindowGeometry.EDGE_TOP | WindowGeometry.EDGE_BOTTOM);
        // ctrl 4 da solo e' lo spostamento dalla barra: non si ridimensiona dall'alto
        if ((n.edges & ~WindowGeometry.EDGE_TOP) == 0) n.edges = WindowGeometry.EDGE_RIGHT | WindowGeometry.EDGE_BOTTOM;
        n.downX = downX;
        n.downY = downY;
        n.last = n.down;
        g = n;
        try { XposedHelpers.callMethod(info, "addRunningAnimationType", ANIM_RESIZE); } catch (Throwable ignored) {}
        if (logged < 20) XLog.i("[resize] inizio: task " + taskId + " " + java.util.Arrays.toString(n.down) + " bordi " + n.edges + " scala " + n.scale0);
    }

    /** Limiti (e scala 1) al WindowManager, come fa HyperOS al rilascio. */
    private static void send(Object handler, Object info, Rect r, boolean withScale) {
        Object token = XposedHelpers.getObjectField(XposedHelpers.callMethod(info, "getTaskInfo"), "token");
        Object wct = XposedHelpers.newInstance(XposedHelpers.findClass("android.window.WindowContainerTransaction", cl));
        XposedHelpers.callMethod(wct, "setBounds", token, new Rect(r));
        if (withScale) {
            Object change = XposedHelpers.newInstance(XposedHelpers.findClass(FreeformWindowsUi.INFO_CHANGE, cl));
            XposedHelpers.callMethod(change, "setMiuiFreeformScale", 1f);
            XposedHelpers.callMethod(wct, "setMiuiFreeformInfoChange", token, change);
        }
        XposedHelpers.callMethod(XposedHelpers.getObjectField(handler, "mRootTaskDisplayAreaOrganizer"), "applyTransaction", wct);
    }

    /** Leash della finestra al rettangolo: posizione, scala 1, ritaglio. */
    private static void place(Object leash, Rect r) {
        if (!(leash instanceof SurfaceControl) || !((SurfaceControl) leash).isValid()) return;
        SurfaceControl.Transaction t = new SurfaceControl.Transaction();
        t.setPosition((SurfaceControl) leash, r.left, r.top);
        try { XposedHelpers.callMethod(t, "setMatrix", leash, 1f, 0f, 0f, 1f); } catch (Throwable ignored) {}
        t.setCrop((SurfaceControl) leash, new Rect(0, 0, r.width(), r.height()));
        t.apply();
    }

    /** La copia dei limiti della shell (base delle animazioni) sul rettangolo nuovo a scala 1. */
    private static void realign(Object info, Rect r) {
        try {
            Object base = XposedHelpers.callMethod(info, "getBaseAnimTarget");
            XposedHelpers.callMethod(base, "setBaseAnimTargetParam", new Rect(r), 1f, 1f, 0f);
        } catch (Throwable t) { if (logged++ < 5) XLog.e("[resize] base delle animazioni non riallineata", t); }
        try {
            Object folme = XposedHelpers.callMethod(info, "getFolmeControl");
            XposedHelpers.callMethod(folme, "setFolmeWidth", (float) r.width());
            XposedHelpers.callMethod(folme, "setFolmeHeight", (float) r.height());
        } catch (Throwable t) { if (logged++ < 5) XLog.e("[resize] misure delle animazioni non riallineate", t); }
    }

    /** Finestra visibile (limiti logici per la scala), in pixel del display. */
    private static int[] visible(Object info) {
        Rect b = (Rect) XposedHelpers.callMethod(info, "getBounds");
        return WindowGeometry.visibleOf(arr(b), scale(info));
    }

    private static float scale(Object info) {
        Object ti = XposedHelpers.callMethod(info, "getTaskInfo");
        float s = FreeformWindowsUi.scaleOf(info, ti);
        return Float.isNaN(s) ? 1f : WindowGeometry.sane(s);
    }

    private static int[] arr(Rect r) {
        return new int[] { r.left, r.top, r.right, r.bottom };
    }

    private static int displayOf(Object info) {
        try {
            Object ti = XposedHelpers.callMethod(info, "getTaskInfo");
            return ti != null ? XposedHelpers.getIntField(ti, "displayId") : -1;
        } catch (Throwable t) { return -1; }
    }

    private static float density(int displayId) {
        try {
            DisplayManager dm = FreeformWindowsUi.appContext.getSystemService(DisplayManager.class);
            Display d = dm.getDisplay(displayId);
            DisplayMetrics m = new DisplayMetrics();
            d.getRealMetrics(m);
            if (m.densityDpi > 0) return m.densityDpi / 160f;
        } catch (Throwable ignored) {}
        return 2f;
    }

    private FreeformResize() {}
}
