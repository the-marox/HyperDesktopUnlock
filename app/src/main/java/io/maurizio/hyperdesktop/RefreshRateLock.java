/*
 * HyperDesktop Unlock
 * Copyright (c) 2026 Maurizio Laschi (the-marox)
 * SPDX-License-Identifier: MIT
 */
package io.maurizio.hyperdesktop;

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
                    Object specs = p.getResult();
                    if (specs == null) return;
                    float hz = targetHz;
                    XposedHelpers.setIntField(specs, "baseModeId", targetModeId);
                    lock(XposedHelpers.getObjectField(specs, "primary"), hz);
                    lock(XposedHelpers.getObjectField(specs, "appRequest"), hz);
                } catch (Throwable t) {
                    if (failures++ < 3) XLog.e("[refresh] correzione frequenza fallita", t);
                }
            }
        }).size();
        Diag.mark("refresh-lock", n > 0);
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
        if (targetDisplay == displayId && targetModeId == modeId) return;
        targetModeId = modeId;
        targetHz = hz;
        targetDisplay = displayId;
        XLog.i("[refresh] frequenza bloccata sul display " + displayId + ": " + hz + "Hz (mode " + modeId + ")");
        poke();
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
        if (d == null) return;
        try {
            Object lock = XposedHelpers.getObjectField(d, "mLock");
            synchronized (lock) {
                XposedHelpers.callMethod(d, "notifyDesiredDisplayModeSpecsChangedLocked");
            }
        } catch (Throwable t) {
            if (failures++ < 3) XLog.e("[refresh] ricalcolo modalita' fallito", t);
        }
    }

    private RefreshRateLock() {}
}
