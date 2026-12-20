/*
 * HyperDesktop Unlock
 * Copyright (c) 2026 Maurizio Laschi (the-marox)
 * SPDX-License-Identifier: MIT
 */
package io.maurizio.hyperdesktop;

import android.content.Context;
import android.graphics.Rect;
import android.hardware.display.DisplayManager;
import android.os.Handler;
import android.os.Looper;
import android.util.DisplayMetrics;
import android.view.Display;
import android.view.SurfaceControl;

import java.lang.reflect.Method;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;

/**
 * Finestre affiancate trascinandole ai bordi del monitor, come su Windows (SystemUI):
 * lasciata col puntatore al bordo sinistro o destro la finestra prende la meta' dello
 * schermo, vicino a un angolo il quarto. Mentre il puntatore e' in una zona compare
 * un'anteprima semitrasparente sotto la finestra.
 *
 * Lo spostamento dalla barra in alto passa da MiuiFreeformModeMoveHandler
 * .handleMotionEvents(info, azione, x, y, vx, vy, puntoIniziale, pin): azione 0/2
 * durante il movimento, 1 al rilascio, x e y sul display del task. Al rilascio HyperOS
 * anima la finestra dove e' stata lasciata; subito dopo la portiamo alla meta' o al
 * quarto con FreeformWindowsUi.toBounds (lo stesso percorso di Win+frecce). Il tutto
 * schermo trascinando in alto non passa di qui (la fascia in alto e' un'area calda
 * della shell) e resta com'e'.
 * (Codice di Miui-WindowManager-Shell.jar, OS4.0.8.0.XOCEUXM, dicembre 2026.)
 */
final class FreeformSnap {

    private static final String MOVE = "com.android.wm.shell.multitasking.miuifreeform.MiuiFreeformModeMoveHandler";
    private static final int ACTION_UP = 1;
    /** Distanza dal bordo del monitor che fa agganciare, in dp. */
    private static final int EDGE_DP = 12;
    private static final int CORNER_DP = 16;
    private static final float[] COLOR = { 0.55f, 0.72f, 1f };
    private static final float ALPHA = 0.28f;

    private static ClassLoader cl;
    private static int logged;

    private static SurfaceControl preview;
    private static int previewDisplay = -1;
    private static int zone = WindowGeometry.SNAP_NONE;

    static void hook(ClassLoader loader) {
        cl = loader;
        Class<?> c = XposedHelpers.findClassIfExists(MOVE, cl);
        int n = 0;
        if (c != null) for (Method m : c.getDeclaredMethods()) {
            Class<?>[] pt = m.getParameterTypes();
            if (!m.getName().equals("handleMotionEvents") || pt.length != 8 || pt[1] != int.class || pt[2] != float.class) continue;
            XposedBridge.hookMethod(m, new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam p) {
                    if (!ModuleState.enabled()) return;
                    try { onMove(p.args); }
                    catch (Throwable t) {
                        hide();
                        if (logged++ < 5) XLog.e("[snap] aggancio ai bordi fallito", t);
                    }
                }
            });
            n++;
        }
        XLog.i("[snap] finestre affiancate trascinandole ai bordi: " + n + " hook");
        Diag.mark("edge-snap", n > 0);
    }

    private static void onMove(Object[] a) {
        Object info = a[0];
        int d = displayOf(info);
        if (d <= 0 || Boolean.TRUE.equals(a[7])) { hide(); return; }
        int action = (Integer) a[1];
        float x = ((Number) a[2]).floatValue(), y = ((Number) a[3]).floatValue();

        Display disp = display(d);
        int[] area = FreeformWindowsUi.usableArea(d);
        if (disp == null || area == null) { hide(); return; }
        DisplayMetrics m = new DisplayMetrics();
        disp.getRealMetrics(m);
        float dp = m.densityDpi > 0 ? m.densityDpi / 160f : 2f;
        int z = WindowGeometry.snapZone(x, y, m.widthPixels, m.heightPixels, 0, Math.round(EDGE_DP * dp));
        int[] v = WindowGeometry.snapRect(z, area[0], area[2], area[1]);

        if (action != ACTION_UP) {
            if (v == null) { hide(); return; }
            if (z != zone) show(d, new Rect(v[0], v[1], v[2], v[3]), XposedHelpers.callMethod(info, "getLeash"), dp);
            zone = z;
            return;
        }
        hide();
        if (v == null) return;
        final int taskId = XposedHelpers.getIntField(XposedHelpers.callMethod(info, "getTaskInfo"), "taskId");
        final int display = d;
        final Rect target = new Rect(v[0], v[1], v[2], v[3]);
        XLog.i("[snap] task " + taskId + " lasciato a (" + Math.round(x) + "," + Math.round(y) + ") -> zona " + z + " " + target);
        Looper looper = Looper.myLooper();
        Runnable go = new Runnable() {
            @Override public void run() {
                try {
                    Object shell = XposedHelpers.callStaticMethod(XposedHelpers.findClass(FreeformWindowsUi.CONTROLLER, cl), "getInstance");
                    FreeformWindowsUi.toBounds(shell, taskId, display, target);
                } catch (Throwable t) { if (logged++ < 5) XLog.e("[snap] finestra non agganciata", t); }
            }
        };
        if (looper != null) new Handler(looper).postDelayed(go, 50);
        else go.run();
    }

    /** Anteprima: un rettangolo colorato sotto la finestra trascinata. */
    private static void show(int d, Rect r, Object leash, float dp) {
        if (preview == null || previewDisplay != d) {
            release();
            preview = create(d);
            previewDisplay = d;
            if (preview == null) return;
            SurfaceControl.Transaction t = new SurfaceControl.Transaction();
            try { XposedHelpers.callMethod(t, "setColor", preview, COLOR); } catch (Throwable ignored) {}
            try { XposedHelpers.callMethod(t, "setCornerRadius", preview, CORNER_DP * dp); } catch (Throwable ignored) {}
            t.setAlpha(preview, ALPHA);
            t.apply();
        }
        SurfaceControl.Transaction t = new SurfaceControl.Transaction();
        t.setPosition(preview, r.left, r.top);
        t.setCrop(preview, new Rect(0, 0, r.width(), r.height()));
        boolean below = false;
        if (leash instanceof SurfaceControl && ((SurfaceControl) leash).isValid()) {
            try { XposedHelpers.callMethod(t, "setRelativeLayer", preview, leash, -1); below = true; } catch (Throwable ignored) {}
        }
        if (!below) t.setLayer(preview, Integer.MAX_VALUE / 2);
        t.setVisibility(preview, true);
        t.apply();
    }

    private static SurfaceControl create(int d) {
        try {
            SurfaceControl.Builder b = new SurfaceControl.Builder().setName("HyperDesktop snap preview");
            XposedHelpers.callMethod(b, "setColorLayer");
            try { XposedHelpers.callMethod(b, "setCallsite", "FreeformSnap"); } catch (Throwable ignored) {}
            Object shell = XposedHelpers.callStaticMethod(XposedHelpers.findClass(FreeformWindowsUi.CONTROLLER, cl), "getInstance");
            Object org = XposedHelpers.getObjectField(XposedHelpers.callMethod(shell, "getMiuiFreeformModeAnimation"),
                    "mRootTaskDisplayAreaOrganizer");
            XposedHelpers.callMethod(org, "attachToDisplayArea", d, b);
            return b.build();
        } catch (Throwable t) {
            if (logged++ < 5) XLog.e("[snap] anteprima non creata", t);
            return null;
        }
    }

    private static void hide() {
        zone = WindowGeometry.SNAP_NONE;
        if (preview == null || !preview.isValid()) return;
        SurfaceControl.Transaction t = new SurfaceControl.Transaction();
        t.setVisibility(preview, false);
        t.apply();
    }

    private static void release() {
        if (preview == null) return;
        try {
            SurfaceControl.Transaction t = new SurfaceControl.Transaction();
            t.reparent(preview, null);
            t.apply();
            preview.release();
        } catch (Throwable ignored) {}
        preview = null;
        previewDisplay = -1;
    }

    private static Display display(int d) {
        Context ctx = FreeformWindowsUi.appContext;
        if (ctx == null) return null;
        DisplayManager dm = ctx.getSystemService(DisplayManager.class);
        return dm != null ? dm.getDisplay(d) : null;
    }

    private static int displayOf(Object info) {
        try {
            Object ti = XposedHelpers.callMethod(info, "getTaskInfo");
            return ti != null ? XposedHelpers.getIntField(ti, "displayId") : -1;
        } catch (Throwable t) { return -1; }
    }

    private FreeformSnap() {}
}
