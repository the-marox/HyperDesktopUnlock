/*
 * HyperDesktop Unlock
 * Copyright (c) 2026 Maurizio Laschi (the-marox)
 * SPDX-License-Identifier: MIT
 */
package io.maurizio.hyperdesktop;

import android.app.Application;
import android.app.Instrumentation;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.graphics.Rect;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage.LoadPackageParam;

/**
 * Parte in SystemUI dei comandi per le finestre (Win+frecce, FreeformWindows).
 *
 * Su HyperOS i limiti di una finestra libera cambiati dal system_server con una
 * WindowContainerTransaction arrivano alla shell solo come transizione di cambio
 * avviata da altri: la shell aggiorna la sua copia dei limiti ma non la leash del
 * task (posizione, ritaglio, scala) ne' la cornice. Nel test 4, dopo Win+sinistra,
 * l'app si ridisegnava piu' larga dentro la cornice vecchia, tagliata a destra.
 *
 * Qui lo spostamento lo fa la shell stessa, col percorso che HyperOS usa per portare
 * una finestra libera a un rettangolo (ritorno ai limiti normali, finestra che evita
 * la tastiera): MiuiFreeformModeAnimation.startAnim(info, rect, 1, 1, 12), che manda
 * la transazione dalla shell e anima leash e cornice. Se la scala di HyperOS non e' 1,
 * prima una transazione con MiuiFreeFormInfoChange.setMiuiFreeformScale(1).
 * (Codice di Miui-WindowManager-Shell.jar, OS4.0.8.0.XOCEUXM, dicembre 2026.)
 *
 * Il system_server manda un broadcast ordinato (Prefs.ACTION_WINDOW, solo per chi ha il
 * permesso del modulo); il risultato 1 dice che la shell ha preso il comando, altrimenti
 * il system_server usa la sua transazione come prima.
 */
final class FreeformWindowsUi {

    static final String EXTRA_TASK = "task", EXTRA_BOUNDS = "bounds", EXTRA_DISPLAY = "display";
    static final int RESULT_DONE = 1;

    private static final String CONTROLLER = "com.android.wm.shell.dagger.MultiTaskingControllerImpl";
    private static final String INFO_CHANGE = "miui.app.MiuiFreeFormManager$MiuiFreeFormInfoChange";
    /** Tipo di animazione di HyperOS per portare la finestra a un rettangolo (applyFreeformAvoidAnimation). */
    private static final int ANIM_TO_BOUNDS = 12;

    private static ClassLoader cl;
    private static boolean registered;
    private static int logged;

    static void hook(LoadPackageParam lp) {
        cl = lp.classLoader;
        if (XposedHelpers.findClassIfExists(CONTROLLER, cl) == null) {
            XLog.i("[windows] shell di HyperOS non trovata: Win+frecce resta nel system_server");
            return;
        }
        XposedHelpers.findAndHookMethod(Instrumentation.class, "callApplicationOnCreate",
                Application.class, new XC_MethodHook() {
            @Override protected void afterHookedMethod(MethodHookParam p) {
                if (registered) return;
                try {
                    Context ctx = (Context) p.args[0];
                    ctx.registerReceiver(RECEIVER, new IntentFilter(Prefs.ACTION_WINDOW),
                            Prefs.PERMISSION_APPLY, null, Context.RECEIVER_EXPORTED);
                    registered = true;
                    XLog.i("[windows] comandi delle finestre pronti in SystemUI");
                } catch (Throwable t) { XLog.e("[windows] registrazione in SystemUI fallita", t); }
            }
        });
    }

    private static final BroadcastReceiver RECEIVER = new BroadcastReceiver() {
        @Override public void onReceive(Context c, Intent i) {
            if (!isOrderedBroadcast() || !ModuleState.enabled()) return;
            final int taskId = i.getIntExtra(EXTRA_TASK, -1);
            final int displayId = i.getIntExtra(EXTRA_DISPLAY, -1);
            final Rect bounds = i.getParcelableExtra(EXTRA_BOUNDS);
            if (taskId < 0 || bounds == null || bounds.isEmpty()) return;
            final Object shell;
            final Object executor;
            try {
                shell = XposedHelpers.callStaticMethod(XposedHelpers.findClass(CONTROLLER, cl), "getInstance");
                executor = XposedHelpers.getObjectField(
                        XposedHelpers.callMethod(shell, "getMiuiFreeformModeController"), "mMainExecutor");
            } catch (Throwable t) {
                if (logged++ < 5) XLog.e("[windows] shell di HyperOS non raggiungibile", t);
                return;
            }
            final PendingResult pr = goAsync();
            Runnable job = new Runnable() {
                @Override public void run() {
                    int code = 0;
                    try {
                        if (toBounds(shell, taskId, displayId, bounds)) code = RESULT_DONE;
                    } catch (Throwable t) {
                        if (logged++ < 5) XLog.e("[windows] spostamento dalla shell fallito", t);
                    } finally {
                        pr.setResultCode(code);
                        pr.finish();
                    }
                }
            };
            try { XposedHelpers.callMethod(executor, "execute", job); }
            catch (Throwable t) { job.run(); }
        }
    };

    /** Sul thread principale della shell. false = la shell non conosce la finestra. */
    private static boolean toBounds(Object shell, int taskId, int displayId, Rect bounds) {
        Object repo = XposedHelpers.callMethod(shell, "getMultiTaskingTaskRepository");
        Object info = XposedHelpers.callMethod(repo, "getMiuiFreeformTaskInfo", taskId);
        if (info == null) {
            XLog.i("[windows] task " + taskId + " non e' una finestra libera per la shell");
            return false;
        }
        Object taskInfo = XposedHelpers.callMethod(info, "getTaskInfo");
        Object token = XposedHelpers.getObjectField(taskInfo, "token");
        float scale = scaleOf(info, taskInfo);
        if (scale != 1f) {
            Object change = XposedHelpers.newInstance(XposedHelpers.findClass(INFO_CHANGE, cl));
            XposedHelpers.callMethod(change, "setMiuiFreeformScale", 1f);
            Object wct = XposedHelpers.newInstance(
                    XposedHelpers.findClass("android.window.WindowContainerTransaction", cl));
            XposedHelpers.callMethod(wct, "setMiuiFreeformInfoChange", token, change);
            Object ctl = XposedHelpers.callMethod(shell, "getMiuiFreeformModeController");
            XposedHelpers.callMethod(XposedHelpers.getObjectField(ctl, "mSyncQueue"), "queue", wct);
        }
        // misure del monitor mentre HyperOS calcola l'animazione (MonitorCaptionInput)
        MonitorCaptionInput.forceMonitorMeasures(displayId);
        Object anim = XposedHelpers.callMethod(shell, "getMiuiFreeformModeAnimation");
        XposedHelpers.callMethod(anim, "startAnim", info, new Rect(bounds), 1f, 1f, ANIM_TO_BOUNDS);
        XLog.i("[windows] shell: task " + taskId + " -> " + bounds + " (scala " + scale + " -> 1)");
        return true;
    }

    /** Scala di HyperOS della finestra per la shell; NaN se sconosciuta (si rimanda 1). */
    private static float scaleOf(Object info, Object taskInfo) {
        try {
            Object v = XposedHelpers.callMethod(info, "getFreeformScale");
            if (v instanceof Float) return (Float) v;
        } catch (Throwable ignored) {}
        try {
            Object stack = XposedHelpers.getObjectField(taskInfo, "miuiFreeFormStackInfo");
            if (stack != null) return XposedHelpers.getFloatField(stack, "freeFormScale");
        } catch (Throwable ignored) {}
        return Float.NaN;
    }

    private FreeformWindowsUi() {}
}
