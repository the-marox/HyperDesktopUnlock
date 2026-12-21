/*
 * HyperDesktop Unlock
 * Copyright (c) 2026 Maurizio Laschi (the-marox)
 * SPDX-License-Identifier: MIT
 */
package io.maurizio.hyperdesktop;

import android.view.Display;
import android.view.View;

import java.lang.reflect.Method;
import java.util.HashSet;
import java.util.Set;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage.LoadPackageParam;

/**
 * Barra di stato del monitor usabile col mouse (SystemUI, 1.15.1).
 *
 * Sul monitor la barra di stato e' quella del telefono. Passando col mouse sulla meta'
 * destra (contenitore system_icons) compariva una capsula scura e da li' la tendina e
 * il centro di controllo non si aprivano piu', ne' trascinando ne' con un clic.
 * Analisi del codice di SystemUI (OS4.0.8.0.XOCEUXM, 21 dic. 2026):
 *  - la capsula e' lo stato "hover" di AOSP per il desktop: StatusOverlayHoverListener
 *    disegna un rettangolo scuro sul contenitore quando il mouse ci entra;
 *  - sullo stesso contenitore PhoneStatusBarViewController mette un OnTouchListener
 *    (createMouseClickListener) che consuma TUTTI gli eventi del mouse, cosi' il gesto
 *    non arriva al gestore di HyperOS che apre tendina e centro di controllo; il "clic"
 *    che fa al rilascio non apre niente perche' Xiaomi ha spento
 *    config_statusBarTapToExpandShade. Col dito non succede (il listener lascia passare
 *    tutto cio' che non viene dal mouse).
 *
 * Fuori dal display 0 il listener del mouse risponde "non gestito" (false), cosi' clic e
 * trascinamento vanno al gestore normale della barra come nella meta' sinistra, e la
 * capsula non viene disegnata. Il telefono resta com'e'.
 */
final class StatusBarMouse {

    private static final String PKG = "com.android.systemui.statusbar.phone.";
    private static final String CONTROLLER = PKG + "PhoneStatusBarViewController";
    private static final String HOVER = PKG + "StatusOverlayHoverListener";

    private static final Set<Class<?>> hooked = new HashSet<>();
    private static int logged, passLogged;

    static void hook(LoadPackageParam lp) {
        ClassLoader cl = lp.classLoader;
        int n = 0;

        // 1. il listener del mouse: per nome, e comunque dal metodo che lo crea
        String[] names = {
                CONTROLLER + "$createMouseClickListener$1",
                CONTROLLER + "$createMouseClickListener$listener$1",
        };
        for (String cn : names) {
            Class<?> c = XposedHelpers.findClassIfExists(cn, cl);
            if (c != null) n += hookListenerClass(c);
        }
        Class<?> ctl = XposedHelpers.findClassIfExists(CONTROLLER, cl);
        if (ctl != null) {
            n += XposedBridge.hookAllMethods(ctl, "createMouseClickListener", new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam p) {
                    Object r = p.getResult();
                    if (r != null) {
                        try { hookListenerClass(r.getClass()); }
                        catch (Throwable t) { if (logged++ < 5) XLog.e("[statusbar] listener del mouse non agganciato", t); }
                    }
                }
            }).size();
        }

        // 2. niente capsula scura sul monitor
        Class<?> hover = XposedHelpers.findClassIfExists(HOVER, cl);
        if (hover != null) {
            for (Method m : hover.getDeclaredMethods()) {
                if (!m.getName().equals("onHover")) continue;
                Class<?>[] pt = m.getParameterTypes();
                if (pt.length < 1 || !View.class.isAssignableFrom(pt[0])) continue;
                final Class<?> rt = m.getReturnType();
                XposedBridge.hookMethod(m, new XC_MethodHook() {
                    @Override protected void beforeHookedMethod(MethodHookParam p) {
                        if (!onMonitor(p.args[0])) return;
                        p.setResult(rt == boolean.class || rt == Boolean.class ? Boolean.FALSE : null);
                    }
                });
                n++;
            }
        }
        XLog.i("[statusbar] barra di stato del monitor col mouse: " + n + " hook");
        Diag.mark("statusbar-mouse", n > 0);
    }

    /** onTouch(View, MotionEvent) della classe del listener: false fuori dal display 0. */
    private static synchronized int hookListenerClass(Class<?> c) {
        if (!hooked.add(c)) return 0;
        int n = 0;
        for (Method m : c.getDeclaredMethods()) {
            if (!m.getName().equals("onTouch") || m.getReturnType() != boolean.class) continue;
            XposedBridge.hookMethod(m, new XC_MethodHook() {
                @Override protected void beforeHookedMethod(MethodHookParam p) {
                    if (p.args.length == 0 || !onMonitor(p.args[0])) return;
                    p.setResult(false);
                    if (passLogged++ < 3) XLog.i("[statusbar] mouse sulla barra del monitor: lasciato a tendina e centro di controllo");
                }
            });
            n++;
        }
        XLog.i("[statusbar] listener del mouse " + c.getName() + ": " + n + " hook");
        return n;
    }

    /** La view sta su un display esterno (e il modulo e' attivo)? */
    private static boolean onMonitor(Object v) {
        if (!(v instanceof View) || !ModuleState.enabled()) return false;
        try {
            Display d = ((View) v).getDisplay();
            int id = d != null ? d.getDisplayId() : (Integer) XposedHelpers.callMethod(((View) v).getContext(), "getDisplayId");
            return id > 0;
        } catch (Throwable t) { return false; }
    }

    private StatusBarMouse() {}
}
