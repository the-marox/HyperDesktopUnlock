/*
 * HyperDesktop Unlock
 * Copyright (c) 2026 Maurizio Laschi (the-marox)
 * SPDX-License-Identifier: MIT
 */
package io.maurizio.hyperdesktop;

import android.content.Context;
import android.hardware.display.DisplayManager;
import android.view.Display;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage.LoadPackageParam;

/**
 * Frequenza fissa del monitor ("Frequenza del monitor (Hz)").
 *
 * Perche' serve: Display.setUserPreferredDisplayMode() da solo NON fissa la frequenza.
 * In AOSP il DisplayModeDirector trasforma la modalita' preferita in un voto sulla sola
 * RISOLUZIONE (PRIORITY_USER_SETTING_DISPLAY_PREFERRED_SIZE = Vote.forSize); la
 * frequenza entra nel voto solo se il flag enableUserRefreshRateForExternalDisplay e'
 * acceso, e su HyperOS non lo e'. La frequenza la sceglievano quindi gli altri voti
 * (modalita' predefinita del monitor, limiti per i display esterni), e il selettore
 * sembrava non fare nulla.
 *
 * Qui si corregge il risultato di DisplayModeDirector.getDesiredDisplayModeSpecs() per
 * il solo monitor: modalita' di base = quella scelta e intervallo fisico chiuso sulla sua
 * frequenza. Dopo ogni cambio di impostazione si chiede al director di ricalcolare.
 * Con l'opzione su "non cambiare"/"nativa", o modulo spento, il risultato resta quello
 * di HyperOS.
 */
final class RefreshRateLock {

    private static volatile int targetDisplay = -1;
    private static volatile int targetModeId = -1;
    private static volatile float targetHz;
    private static volatile Object director;
    private static int failures;
    /** Ultima modalita' gia' scritta nel log dal hook (per non ripetere la riga a ogni chiamata). */
    private static volatile int loggedModeId = -1;
    private static final long CHECK_DELAY_MS = 2500;

    static void hook(LoadPackageParam lp) {
        Class<?> c = XposedHelpers.findClassIfExists(
                "com.android.server.display.mode.DisplayModeDirector", lp.classLoader);
        if (c == null) c = XposedHelpers.findClassIfExists(
                "com.android.server.display.DisplayModeDirector", lp.classLoader);
        if (c == null) {
            XLog.i("[refresh] DisplayModeDirector non trovato");
            Diag.mark("refresh-lock", false);
            return;
        }
        XposedBridge.hookAllConstructors(c, new XC_MethodHook() {
            @Override protected void afterHookedMethod(MethodHookParam p) { director = p.thisObject; }
        });
        int n = XposedBridge.hookAllMethods(c, "getDesiredDisplayModeSpecs", new XC_MethodHook() {
            @Override protected void afterHookedMethod(MethodHookParam p) {
                director = p.thisObject;
                int id = targetDisplay;
                if (id < 0) return;
                try {
                    if (p.args.length < 1 || !(p.args[0] instanceof Integer)
                            || (Integer) p.args[0] != id) return;
                    if (!ModuleState.enabled()) return;
                    Object orig = p.getResult();
                    if (orig == null) return;
                    // Si restituisce una copia nuova invece di modificare l'oggetto del
                    // director: il display confronta le specifiche nuove con quelle salvate
                    // (equals) e oggetti condivisi farebbero sembrare tutto invariato.
                    Object specs = XposedHelpers.newInstance(orig.getClass());
                    XposedHelpers.callMethod(specs, "copyFrom", orig);
                    float hz = targetHz;
                    int mode = targetModeId;
                    XposedHelpers.setIntField(specs, "baseModeId", mode);
                    lock(XposedHelpers.getObjectField(specs, "primary"), hz);
                    lock(XposedHelpers.getObjectField(specs, "appRequest"), hz);
                    p.setResult(specs);
                    if (loggedModeId != mode) {
                        loggedModeId = mode;
                        XLog.i("[refresh] modalita' desiderate del display " + id + ": " + orig);
                        XLog.i("[refresh]   -> " + specs);
                    }
                } catch (Throwable t) {
                    if (failures++ < 3) XLog.e("[refresh] correzione frequenza fallita", t);
                }
            }
        }).size();
        Diag.mark("refresh-lock", n > 0);
        hookDevice(lp);
    }

    private static volatile int deviceLoggedModeId = -1;

    /** Solo diagnostica: le specifiche arrivano davvero al display fisico del monitor? */
    private static void hookDevice(LoadPackageParam lp) {
        try {
            Class<?> dev = XposedHelpers.findClassIfExists(
                    "com.android.server.display.LocalDisplayAdapter$LocalDisplayDevice", lp.classLoader);
            if (dev == null) { XLog.i("[refresh] LocalDisplayDevice non trovato (solo diagnostica)"); return; }
            XposedBridge.hookAllMethods(dev, "setDesiredDisplayModeSpecsLocked", new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam p) {
                    try {
                        int mode = targetModeId;
                        if (targetDisplay < 0 || p.args.length < 1 || p.args[0] == null) return;
                        if (XposedHelpers.getIntField(p.args[0], "baseModeId") != mode) return;
                        if (deviceLoggedModeId == mode) return;
                        deviceLoggedModeId = mode;
                        XLog.i("[refresh] specifiche arrivate al display fisico: mode " + mode);
                    } catch (Throwable ignored) {}
                }
            });
        } catch (Throwable t) { XLog.e("[refresh] hook diagnostico del display fisico fallito", t); }
    }

    /** RefreshRateRanges: fisico chiuso su hz, rendering al massimo hz. */
    private static void lock(Object ranges, float hz) {
        if (ranges == null) return;
        Object phys = XposedHelpers.getObjectField(ranges, "physical");
        XposedHelpers.setFloatField(phys, "min", hz);
        XposedHelpers.setFloatField(phys, "max", hz);
        Object render = XposedHelpers.getObjectField(ranges, "render");
        if (XposedHelpers.getFloatField(render, "min") > hz) XposedHelpers.setFloatField(render, "min", 0f);
        XposedHelpers.setFloatField(render, "max", hz);
    }

    static void set(int displayId, int modeId, float hz) {
        if (targetDisplay == displayId && targetModeId == modeId) { scheduleCheck(displayId); return; }
        targetModeId = modeId;
        targetHz = hz;
        targetDisplay = displayId;
        loggedModeId = -1;
        deviceLoggedModeId = -1;
        XLog.i("[refresh] frequenza bloccata sul display " + displayId + ": " + hz + "Hz (mode " + modeId + ")");
        poke();
        scheduleCheck(displayId);
    }

    /** Diagnostica: dopo il cambio, quale modalita' e' davvero attiva sul monitor. */
    private static void scheduleCheck(final int displayId) {
        try {
            AltTabHooks.handler().postDelayed(new Runnable() {
                @Override public void run() {
                    try {
                        Context ctx = AltTabHooks.systemContext();
                        DisplayManager dm = ctx != null ? ctx.getSystemService(DisplayManager.class) : null;
                        Display d = dm != null ? dm.getDisplay(displayId) : null;
                        if (d == null) return;
                        Display.Mode m = d.getMode();
                        String ok = targetDisplay != displayId ? "" : (m.getModeId() == targetModeId ? " (OK)" : " (DIVERSA da mode " + targetModeId + ")");
                        XLog.i("[refresh] modalita' attiva sul display " + displayId + ": mode " + m.getModeId()
                                + " " + m.getPhysicalWidth() + "x" + m.getPhysicalHeight() + "@" + m.getRefreshRate() + "Hz" + ok);
                    } catch (Throwable t) { XLog.e("[refresh] verifica modalita' fallita", t); }
                }
            }, CHECK_DELAY_MS);
        } catch (Throwable ignored) {}
    }

    static void clear() {
        if (targetDisplay < 0) return;
        targetDisplay = -1;
        targetModeId = -1;
        XLog.i("[refresh] frequenza libera (scelta di HyperOS)");
        poke();
    }

    /** Fa ricalcolare al director le modalita' desiderate (e quindi richiamare il nostro hook). */
    private static void poke() {
        Object d = director;
        if (d == null) { XLog.i("[refresh] DisplayModeDirector non ancora visto: ricalcolo al prossimo cambio del display"); return; }
        try {
            Object lock = XposedHelpers.getObjectField(d, "mLock");
            synchronized (lock) {
                XposedHelpers.callMethod(d, "notifyDesiredDisplayModeSpecsChangedLocked");
            }
            XLog.i("[refresh] ricalcolo chiesto a " + d.getClass().getName());
        } catch (Throwable t) {
            if (failures++ < 3) XLog.e("[refresh] ricalcolo modalita' fallito", t);
        }
    }

    private RefreshRateLock() {}
}
