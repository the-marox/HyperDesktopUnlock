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
            // su HyperOS createMouseClickListener non esiste (codice dentro onViewAttached):
            // i controller li raccogliamo dal costruttore e da onViewAttached
            XC_MethodHook collect = new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam p) {
                    if (!controllers.contains(p.thisObject)) controllers.add(p.thisObject);
                }
            };
            n += XposedBridge.hookAllConstructors(ctl, collect).size();
            n += XposedBridge.hookAllMethods(ctl, "onViewAttached", collect).size();
            n += XposedBridge.hookAllMethods(ctl, "createMouseClickListener", new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam p) {
                    if (!controllers.contains(p.thisObject)) controllers.add(p.thisObject);
                    Object r = p.getResult();
                    if (r != null) {
                        try { hookListenerClass(r.getClass()); }
                        catch (Throwable t) { if (logged++ < 5) XLog.e("[statusbar] listener del mouse non agganciato", t); }
                    }
                }
            }).size();
        }

        // 3. il display su cui aprire tendina e centro di controllo (vedi recordDisplay)
        n += hookShadeDisplay(cl);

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

    private static final String STATUS_BAR_VIEW = PKG + "PhoneStatusBarView";
    /** Controller delle barre di stato (uno per display), raccolti alla creazione del listener. */
    private static final java.util.List<Object> controllers = new java.util.concurrent.CopyOnWriteArrayList<>();
    /** Ultimo display registrato da noi per la tendina (0 = telefono). */
    private static volatile int recorded;
    private static long lastDown = -1;
    private static int recordLogged;

    /**
     * Tendina e centro di controllo (stessa finestra, NotificationShadeWindowView) si
     * aprono sul display di StatusBarTouchShadeDisplayPolicy.currentDisplayId, scritto solo
     * da PhoneStatusBarViewController.dispatchEventToShadeDisplayPolicy: lo chiama il
     * listener del mouse al rilascio, non il percorso normale della barra
     * (MiuiStatusBarTouchHandler). Saltando il listener (punto 1) la tendina finiva sul
     * telefono (test5). Allo DOWN sulla barra di un display esterno registriamo quel
     * display; allo DOWN sulla barra del telefono, se avevamo registrato il monitor,
     * rimettiamo il telefono.
     */
    private static int hookShadeDisplay(ClassLoader cl) {
        Class<?> view = XposedHelpers.findClassIfExists(STATUS_BAR_VIEW, cl);
        if (view == null) { XLog.i("[statusbar] PhoneStatusBarView non trovata"); return 0; }
        XC_MethodHook down = new XC_MethodHook() {
            @Override protected void beforeHookedMethod(MethodHookParam p) {
                if (p.args.length == 0 || !(p.args[0] instanceof android.view.MotionEvent)) return;
                android.view.MotionEvent e = (android.view.MotionEvent) p.args[0];
                if (e.getActionMasked() != android.view.MotionEvent.ACTION_DOWN) return;
                synchronized (StatusBarMouse.class) {
                    if (e.getDownTime() == lastDown) return;   // intercept + touch dello stesso gesto
                    lastDown = e.getDownTime();
                }
                try { recordDisplay(p.thisObject, e); }
                catch (Throwable t) { if (logged++ < 5) XLog.e("[statusbar] display della tendina non registrato", t); }
            }
        };
        int n = 0;
        for (String name : new String[] { "onInterceptTouchEvent", "onTouchEvent" }) {
            Method m = XposedHelpers.findMethodExactIfExists(view, name, android.view.MotionEvent.class);
            if (m != null) { XposedBridge.hookMethod(m, down); n++; }
        }
        XLog.i("[statusbar] display della tendina dal tocco sulla barra: " + n + " hook");
        return n + hookControlCenterZone(cl);
    }

    private static final String CC_HANDLER = "com.miui.systemui.controlcenter.container.ControlCenterEventHandlerImpl";
    /** Larghezza del monitor mentre handleExpandEvent decide la zona per un DOWN sul monitor. */
    private static final ThreadLocal<float[]> zoneWidth = new ThreadLocal<>();
    private static int zoneLogged;

    /**
     * Centro di controllo o notifiche: ControlCenterEventHandlerImpl.handleExpandEvent
     * decide al DOWN con calculateCtrlHotZone(left, larghezza, rtl), dove la larghezza e'
     * quella del contesto globale (il TELEFONO) e la x quella del monitor: sul monitor il
     * centro di controllo si apriva solo tra x 600 e 1200 circa. Durante quella decisione,
     * per un evento del monitor, passiamo la larghezza del monitor.
     */
    private static int hookControlCenterZone(ClassLoader cl) {
        Class<?> h = XposedHelpers.findClassIfExists(CC_HANDLER, cl);
        if (h == null) { XLog.i("[statusbar] ControlCenterEventHandlerImpl non trovata: zona del centro di controllo invariata"); return 0; }
        int n = XposedBridge.hookAllMethods(h, "handleExpandEvent", new XC_MethodHook() {
            @Override protected void beforeHookedMethod(MethodHookParam p) {
                zoneWidth.remove();
                if (!ModuleState.enabled() || p.args.length == 0 || !(p.args[0] instanceof android.view.MotionEvent)) return;
                android.view.MotionEvent e = (android.view.MotionEvent) p.args[0];
                if (e.getActionMasked() != android.view.MotionEvent.ACTION_DOWN) return;
                try {
                    int d = (Integer) XposedHelpers.callMethod(e, "getDisplayId");
                    if (d <= 0) return;
                    android.content.Context c = (android.content.Context) XposedHelpers.getObjectField(p.thisObject, "context");
                    Display disp = c.getSystemService(android.hardware.display.DisplayManager.class).getDisplay(d);
                    if (disp == null) return;
                    android.graphics.Point size = new android.graphics.Point();
                    disp.getRealSize(size);
                    if (size.x > 0) zoneWidth.set(new float[] { size.x });
                } catch (Throwable t) { if (logged++ < 5) XLog.e("[statusbar] larghezza del monitor per il centro di controllo non letta", t); }
            }
            @Override protected void afterHookedMethod(MethodHookParam p) { zoneWidth.remove(); }
        }).size();
        n += XposedBridge.hookAllMethods(h, "calculateCtrlHotZone", new XC_MethodHook() {
            @Override protected void beforeHookedMethod(MethodHookParam p) {
                float[] w = zoneWidth.get();
                if (w == null || p.args.length < 2 || !(p.args[0] instanceof Float) || !(p.args[1] instanceof Float)) return;
                float left = (Float) p.args[0];
                p.args[1] = Math.max(1f, w[0] - left);
                if (zoneLogged++ < 3) XLog.i("[statusbar] zona del centro di controllo con la larghezza del monitor (" + (int) w[0] + " px)");
            }
        }).size();
        XLog.i("[statusbar] zona del centro di controllo sul monitor: " + n + " hook");
        return n;
    }

    private static void recordDisplay(Object view, android.view.MotionEvent e) {
        if (!ModuleState.enabled()) return;
        int d = (Integer) XposedHelpers.callMethod(e, "getDisplayId");
        if (d == 0 && recorded == 0) return;   // telefono: HyperOS com'e'
        // il display lo prende dall'evento: va bene qualunque controller, meglio il suo
        Object ctl = controllerOf(view);
        if (ctl == null && !controllers.isEmpty()) ctl = controllers.get(0);
        if (ctl == null) {
            if (recordLogged++ < 3) XLog.i("[statusbar] nessun controller della barra di stato: display " + d + " non registrato");
            return;
        }
        try {
            XposedHelpers.callStaticMethod(ctl.getClass(), "access$dispatchEventToShadeDisplayPolicy", ctl, e);
        } catch (Throwable t) {
            XposedHelpers.callMethod(ctl, "dispatchEventToShadeDisplayPolicy", e);
        }
        recorded = d;
        if (recordLogged++ < 6) XLog.i("[statusbar] tendina e centro di controllo sul display " + d);
    }

    /** Il controller la cui view e' la barra toccata. */
    private static Object controllerOf(Object view) {
        for (Object c : controllers) {
            try {
                Object v = XposedHelpers.getObjectField(c, "mView");
                if (v == view) return c;
            } catch (Throwable ignored) {}
        }
        return null;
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
