/*
 * HyperDesktop Unlock
 * Copyright (c) 2026 Maurizio Laschi (the-marox)
 * SPDX-License-Identifier: MIT
 */
package io.maurizio.hyperdesktop;

import android.graphics.Rect;

import java.lang.reflect.Method;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage.LoadPackageParam;

/**
 * Opzione sperimentale (1.14.0, spenta di default): app aperte IN FINESTRA sul monitor.
 *
 * Le prove di dicembre 2026 sullo Xiaomi 15 (HyperOS 4) mostrano che il monitor
 * accetta le finestre libere, ma solo se all'avvio si chiede esplicitamente la
 * modalita' freeform (am start --windowingMode 5): chiedere solo un rettangolo piu'
 * piccolo apre comunque l'app a schermo intero. Qui facciamo la stessa richiesta per
 * ogni app che parte sul monitor, nel punto in cui il sistema decide dove e come
 * aprirla: LaunchParamsController.calculate (system_server). Il risultato (classe
 * LaunchParams) dice display, modalita' e limiti del nuovo task; noi cambiamo solo
 * modalita' (5 = freeform) e, se vuoti, i limiti.
 *
 * Non si tocca: il telefono, il dock (Prefs.launcherPkg) e le altre home/recenti,
 * le app gia' aperte (task esistente), chi chiede gia' una modalita' precisa
 * (ActivityOptions, per esempio un video in picture-in-picture) e i task in una
 * modalita' diversa da schermo intero/indefinita.
 *
 * Gira sotto il lock globale del WindowManager: niente letture da file (refresh()
 * aggiorna i campi volatili fuori dal lock, come MonitorInsets).
 */
final class FreeformLaunch {

    static final int WINDOWING_MODE_UNDEFINED  = 0;
    static final int WINDOWING_MODE_FULLSCREEN = 1;
    static final int WINDOWING_MODE_FREEFORM   = 5;
    private static final int ACTIVITY_TYPE_UNDEFINED = 0;
    private static final int ACTIVITY_TYPE_STANDARD  = 1;

    static volatile boolean enabled;
    private static volatile String dockPkg = Prefs.D_LAUNCHER_PKG;
    private static volatile int logged;

    static void hook(LoadPackageParam lp) {
        Class<?> c = XposedHelpers.findClassIfExists("com.android.server.wm.LaunchParamsController", lp.classLoader);
        if (c == null) { XLog.i("[freeform] LaunchParamsController non trovata"); Diag.mark("freeform", false); return; }
        int n = 0;
        for (Method m : c.getDeclaredMethods()) {
            if (!m.getName().equals("calculate")) continue;
            Class<?>[] pt = m.getParameterTypes();
            if (pt.length == 0 || !pt[pt.length - 1].getName().endsWith("LaunchParams")) continue;
            try {
                XposedBridge.hookMethod(m, new XC_MethodHook() {
                    @Override protected void afterHookedMethod(MethodHookParam p) {
                        if (!enabled || p.hasThrowable() || !ModuleState.enabled()) return;
                        try { adjust(p.args); }
                        catch (Throwable t) { if (logged++ < 4) XLog.e("[freeform] calcolo fallito", t); }
                    }
                });
                n++;
            } catch (Throwable t) { XLog.e("[freeform] hook calculate fallito", t); }
        }
        XLog.i("[freeform] app in finestra sul monitor: " + n + " hook su LaunchParamsController.calculate");
        Diag.mark("freeform", n > 0);
    }

    /** args di calculate(Task, WindowLayout, ActivityRecord, ActivityRecord, ActivityOptions, Request, int, LaunchParams). */
    private static void adjust(Object[] args) {
        int ext = ExternalDisplayGate.externalId;
        if (ext <= 0 || !ExternalDisplayGate.present) return;

        Object task = null, activity = null, options = null, result = args[args.length - 1];
        for (Object a : args) {
            if (a == null) continue;
            String cn = a.getClass().getName();
            if (task == null && cn.equals("com.android.server.wm.Task")) task = a;
            else if (activity == null && cn.equals("com.android.server.wm.ActivityRecord")) activity = a;
            else if (options == null && a instanceof android.app.ActivityOptions) options = a;
        }
        if (task != null || activity == null || result == null) return;   // solo task nuovi

        Object tda = XposedHelpers.getObjectField(result, "mPreferredTaskDisplayArea");
        if (tda == null || displayIdOf(tda) != ext) return;

        int mode = XposedHelpers.getIntField(result, "mWindowingMode");
        if (mode != WINDOWING_MODE_UNDEFINED && mode != WINDOWING_MODE_FULLSCREEN) return;
        if (options != null && intCall(options, "getLaunchWindowingMode", 0) != WINDOWING_MODE_UNDEFINED) return;

        int type = intCall(activity, "getActivityType", ACTIVITY_TYPE_STANDARD);
        if (type != ACTIVITY_TYPE_UNDEFINED && type != ACTIVITY_TYPE_STANDARD) return;   // home, recenti, assistente
        String pkg = (String) XposedHelpers.getObjectField(activity, "packageName");
        if (pkg == null || pkg.equals(dockPkg)) return;

        XposedHelpers.setIntField(result, "mWindowingMode", WINDOWING_MODE_FREEFORM);
        Rect b = (Rect) XposedHelpers.getObjectField(result, "mBounds");
        if (b != null && b.isEmpty()) {
            Rect area = (Rect) XposedHelpers.callMethod(tda, "getBounds");
            if (area != null && !area.isEmpty()) {
                float scale = FreeformWindows.lastScale;
                int[] v = WindowGeometry.defaultVisible(area.width(), area.height(), FreeformWindows.topInset);
                int[] l = WindowGeometry.logicalFor(v, scale);
                b.set(area.left + l[0], area.top + l[1], area.left + l[2], area.top + l[3]);
            }
        }
        if (logged < 12) {
            logged++;
            XLog.i("[freeform] " + pkg + " aperta in finestra sul display " + ext + " " + b);
        }
    }

    static int displayIdOf(Object container) {
        try { return (Integer) XposedHelpers.callMethod(container, "getDisplayId"); }
        catch (Throwable ignored) {}
        try {
            Object dc = XposedHelpers.callMethod(container, "getDisplayContent");
            return dc != null ? XposedHelpers.getIntField(dc, "mDisplayId") : -1;
        } catch (Throwable t) { return -1; }
    }

    private static int intCall(Object o, String m, int def) {
        try { return (Integer) XposedHelpers.callMethod(o, m); } catch (Throwable t) { return def; }
    }

    /** Rilegge l'opzione, fuori dal lock: al collegamento e quando l'app cambia le impostazioni. */
    static void refresh() {
        boolean on = Prefs.freeformLaunch();
        dockPkg = Prefs.launcherPkg();
        logged = 0;
        if (on != enabled) XLog.i("[freeform] app in finestra sul monitor: " + (on ? "ATTIVO" : "spento"));
        enabled = on;
    }

    private FreeformLaunch() {}
}
