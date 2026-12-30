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
        hookScale(lp.classLoader);
        hookMiuiOptions(lp.classLoader);
        hookOrder(lp.classLoader);
    }

    /**
     * Ordine delle finestre sul monitor come su un desktop. HyperOS rende "sempre in primo
     * piano" (alwaysOnTop) ogni finestra libera: sul telefono galleggia sopra l'app a
     * schermo intero. Ma TaskDisplayArea tiene i task alwaysOnTop in una fascia sopra gli
     * altri, quindi sul monitor (test 10) Win+Giu' non mandava dietro la finestra, e un
     * clic su una finestra o un'app che aveva perso alwaysOnTop non la portava davanti
     * (MiuiFreeFormManagerService.adjustMovedToTopIfNeed). Tutti i punti che lo
     * impostano (avvio, ritorno dai recenti o dal dock, WCT della shell) passano da
     * Task.setAlwaysOnTop: sul monitor, per le finestre libere, resta false.
     *
     * Senza alwaysOnTop un clic sul desktop del dock (home) porterebbe la home sopra a
     * tutte le finestre (WindowManagerService.handleTaskFocusChange la lascia passare se
     * la finestra a fuoco e' libera): sul monitor il clic sulla home non la sposta.
     */
    private static void hookOrder(ClassLoader cl) {
        int n = 0;
        Class<?> task = XposedHelpers.findClassIfExists("com.android.server.wm.Task", cl);
        if (task != null) n += XposedBridge.hookAllMethods(task, "setAlwaysOnTop", new XC_MethodHook() {
            @Override protected void beforeHookedMethod(MethodHookParam p) {
                if (!enabled || p.args.length != 1 || !Boolean.TRUE.equals(p.args[0]) || !ModuleState.enabled()) return;
                try {
                    if (!onMonitor(p.thisObject) || intCall(p.thisObject, "getWindowingMode", -1) != WINDOWING_MODE_FREEFORM) return;
                    p.args[0] = false;
                    if (orderLogged++ < 10) XLog.i("[freeform] task " + intCall(p.thisObject, "getRootTaskId", -1) + " sul monitor: niente 'sempre in primo piano'");
                } catch (Throwable t) { if (logged++ < 4) XLog.e("[freeform] alwaysOnTop non controllato", t); }
            }
        }).size();
        Class<?> wms = XposedHelpers.findClassIfExists("com.android.server.wm.WindowManagerService", cl);
        if (wms != null) n += XposedBridge.hookAllMethods(wms, "handleTaskFocusChange", new XC_MethodHook() {
            @Override protected void beforeHookedMethod(MethodHookParam p) {
                if (!enabled || p.args.length == 0 || p.args[0] == null || !ModuleState.enabled()) return;
                try {
                    Object t = p.args[0];
                    if (!onMonitor(t) || !Boolean.TRUE.equals(XposedHelpers.callMethod(t, "isActivityTypeHome"))) return;
                    p.setResult(null);
                    if (orderLogged++ < 10) XLog.i("[freeform] clic sul desktop del monitor: la home resta sotto le finestre");
                } catch (Throwable t) { if (logged++ < 4) XLog.e("[freeform] clic sulla home non controllato", t); }
            }
        }).size();
        XLog.i("[freeform] ordine delle finestre sul monitor: " + n + " hook");
        Diag.mark("freeform-order", n >= 2);
        hookReuseToFront(cl);
    }
    private static volatile int orderLogged;

    /**
     * App gia' aperta riaperta dal dock (1.16.2). SmartDock senza Shizuku non conosce i task:
     * al clic su un'app gia' aperta rilancia l'intent principale. In AOSP 17 ActivityStarter
     * riusa il task e lo porta davanti (setTargetRootTaskIfNeeded), e sul test 1 e' andata
     * cosi' per un task ridotto a icona. Per una finestra visibile ma coperta il report non
     * mostrava nulla: la causa in HyperOS non e' ancora nota. Per questo ci sono due punti:
     * qui dentro ActivityStarter, e un controllo a cose fatte (hookDockStart) che non
     * dipende dalla strada presa dal sistema.
     */
    private static void hookReuseToFront(ClassLoader cl) {
        Class<?> st = XposedHelpers.findClassIfExists("com.android.server.wm.ActivityStarter", cl);
        int n = st == null ? 0 : XposedBridge.hookAllMethods(st, "setTargetRootTaskIfNeeded", new XC_MethodHook() {
            @Override protected void afterHookedMethod(MethodHookParam p) {
                if (!enabled || p.hasThrowable() || p.args.length < 1 || p.args[0] == null || !ModuleState.enabled()) return;
                try { raiseReused(p.thisObject, p.args[0]); }
                catch (Throwable t) { if (frontLogged++ < 4) XLog.e("[freeform] app riaperta non portata davanti", t); }
            }
        }).size();
        int m = hookDockStart(cl);
        XLog.i("[freeform] app riaperte dal dock davanti alle altre: " + n + " hook, avvii dal dock " + m);
        Diag.mark("freeform-front", n > 0 && m > 0);
    }
    private static volatile int frontLogged;
    private static volatile int startLogged;

    /** Ingresso di Context.startActivity e di ActivityManager.moveTaskToFront in system_server. */
    private static int hookDockStart(ClassLoader cl) {
        Class<?> atms = XposedHelpers.findClassIfExists("com.android.server.wm.ActivityTaskManagerService", cl);
        if (atms == null) return 0;
        int n = XposedBridge.hookAllMethods(atms, "startActivity", new XC_MethodHook() {
            @Override protected void afterHookedMethod(MethodHookParam p) {
                if (!enabled || !ModuleState.enabled() || !fromDock(p.args)) return;
                try {
                    int ext = ExternalDisplayGate.externalId;
                    if (ext <= 0 || !ExternalDisplayGate.present) return;
                    String pkg = null;
                    for (Object a : p.args) if (a instanceof android.content.Intent) {
                        android.content.Intent i = (android.content.Intent) a;
                        pkg = i.getComponent() != null ? i.getComponent().getPackageName() : i.getPackage();
                        break;
                    }
                    if (startLogged < 40) {
                        startLogged++;
                        XLog.i("[freeform] clic sul dock: avvio di " + pkg + ", risultato "
                                + (p.hasThrowable() ? p.getThrowable().toString() : String.valueOf(p.getResult())));
                    }
                    if (pkg == null || pkg.equals(dockPkg) || p.hasThrowable()) return;
                    final String target = pkg;
                    AltTabHooks.handler().postDelayed(() -> checkFront(ext, target, true), 200);
                } catch (Throwable t) { if (frontLogged++ < 4) XLog.e("[freeform] avvio dal dock non controllato", t); }
            }
        }).size();
        XposedBridge.hookAllMethods(atms, "moveTaskToFront", new XC_MethodHook() {
            @Override protected void beforeHookedMethod(MethodHookParam p) {
                if (!enabled || startLogged >= 40 || !ModuleState.enabled() || !fromDock(p.args)) return;
                startLogged++;
                XLog.i("[freeform] clic sul dock: richiamo del task " + (p.args.length > 2 ? p.args[2] : "?"));
            }
        });
        return n;
    }

    /** Il pacchetto chiamante e' il primo argomento String di entrambi i metodi. */
    private static boolean fromDock(Object[] args) {
        for (Object a : args) if (a instanceof String) return a.equals(dockPkg);
        return false;
    }

    /** Thread di AltTabHooks, senza lock: la finestra dell'app cliccata e' la prima del monitor? */
    private static void checkFront(int ext, String pkg, boolean fix) {
        try {
            if (!enabled || !ExternalDisplayGate.present || ExternalDisplayGate.externalId != ext) return;
            StringBuilder order = new StringBuilder();
            int first = -1, target = -1;
            for (android.app.ActivityManager.RunningTaskInfo t : AltTabHooks.appTasks(ext)) {
                android.content.ComponentName c = t.baseActivity != null ? t.baseActivity : t.topActivity;
                String name = c != null ? c.getPackageName() : "?";
                if (first < 0) first = t.taskId;
                if (target < 0 && pkg.equals(name)) target = t.taskId;
                order.append(' ').append(t.taskId).append('=').append(name);
            }
            boolean raise = fix && target >= 0 && target != first;
            if (startLogged < 40) {
                startLogged++;
                XLog.i("[freeform] " + pkg + (target < 0 ? ": nessuna finestra sul monitor" : target == first ? ": davanti" : ": dietro")
                        + (raise ? ", la porto davanti" : "") + "; ordine:" + order);
            }
            if (!raise) return;
            AltTabHooks.moveToFront(target);
            AltTabHooks.handler().postDelayed(() -> checkFront(ext, pkg, false), 400);
        } catch (Throwable t) { if (frontLogged++ < 4) XLog.e("[freeform] ordine sul monitor non controllato", t); }
    }

    private static void raiseReused(Object starter, Object intentActivity) {
        Object task = XposedHelpers.callMethod(intentActivity, "getTask");
        if (task == null) return;
        Object root = XposedHelpers.callMethod(task, "getRootTask");
        if (root == null) root = task;
        if (!onMonitor(root) || intCall(root, "getWindowingMode", -1) != WINDOWING_MODE_FREEFORM) return;
        Object started = fieldOrNull(starter, "mStartActivity");
        String from = started != null ? (String) fieldOrNull(started, "launchedFromPackage") : null;
        if (from == null || !from.equals(dockPkg)) return;
        Object tda = XposedHelpers.callMethod(root, "getDisplayArea");
        Object top = tda != null ? XposedHelpers.callMethod(tda, "getTopRootTask") : null;
        int id = intCall(root, "getRootTaskId", -1);
        Object moved = fieldOrNull(starter, "mMovedToFront");
        String why = "spostato=" + moved + " evita=" + fieldOrNull(starter, "mAvoidMoveToFront")
                + "/" + fieldOrNull(starter, "mCanMoveToFrontCode");
        if (top == root || top == null) {
            if (frontLogged < 20) { frontLogged++; XLog.i("[freeform] task " + id + " riaperto dal dock: gia' davanti (" + why + ")"); }
            return;
        }
        String above = String.valueOf(fieldOrNull(top, "affinity"));
        XposedHelpers.callMethod(root, "moveToFront", "hyperdesktop: riaperta dal dock");
        try { XposedHelpers.setBooleanField(starter, "mMovedToFront", true); } catch (Throwable ignored) {}
        if (frontLogged < 20) {
            frontLogged++;
            XLog.i("[freeform] task " + id + " riaperto dal dock era dietro a " + above + ": portato davanti (" + why + ")");
        }
    }

    private static Object fieldOrNull(Object o, String f) {
        try { return XposedHelpers.getObjectField(o, f); } catch (Throwable t) { return null; }
    }

    /** Task sul monitor (lock del WindowManager: solo campi e getter). */
    private static boolean onMonitor(Object task) {
        int ext = ExternalDisplayGate.externalId;
        return ext > 0 && ExternalDisplayGate.present && displayIdOf(task) == ext;
    }

    /**
     * HyperOS legge le opzioni di avvio PRIMA di LaunchParamsController
     * (MiuiFreeformServiceImpl.addLaunchFreeformActivityOptionIfNeed, log del test 2:
     * "skip due to already set freeform options.getLaunchWindowingMode(): 1") e lo schermo
     * intero chiesto da SmartDock vince comunque. Qui, con l'opzione accesa, uno schermo
     * intero chiesto per il monitor diventa una finestra (non per il dock e i giochi).
     */
    private static void hookMiuiOptions(ClassLoader cl) {
        Class<?> c = XposedHelpers.findClassIfExists("com.android.server.wm.MiuiFreeformServiceImpl", cl);
        if (c == null) { XLog.i("[freeform] MiuiFreeformServiceImpl non trovata"); return; }
        int n = XposedBridge.hookAllMethods(c, "addLaunchFreeformActivityOptionIfNeed", new XC_MethodHook() {
            @Override protected void beforeHookedMethod(MethodHookParam p) {
                if (!enabled || !ModuleState.enabled()) return;
                try { overrideFullscreen(p.args); }
                catch (Throwable t) { if (logged++ < 4) XLog.e("[freeform] opzioni HyperOS non lette", t); }
            }
        }).size();
        XLog.i("[freeform] opzioni di avvio HyperOS: " + n + " hook");
    }

    /** Le ultime opzioni passate da schermo intero a finestra (le riconosce adjust()). */
    private static volatile Object overridden;

    private static void overrideFullscreen(Object[] args) {
        int ext = ExternalDisplayGate.externalId;
        if (ext <= 0 || !ExternalDisplayGate.present) return;
        android.app.ActivityOptions o = null;
        String pkg = null;
        android.content.pm.ActivityInfo info = null;
        for (Object a : args) {
            if (a instanceof android.app.ActivityOptions) o = (android.app.ActivityOptions) a;
            else if (a instanceof android.content.Intent && ((android.content.Intent) a).getComponent() != null)
                pkg = ((android.content.Intent) a).getComponent().getPackageName();
            else if (a instanceof android.content.pm.ActivityInfo) info = (android.content.pm.ActivityInfo) a;
            else if (a != null && a.getClass().getName().equals("com.android.server.wm.ActivityRecord")) {
                try { pkg = (String) XposedHelpers.getObjectField(a, "packageName"); } catch (Throwable ignored) {}
                try { info = (android.content.pm.ActivityInfo) XposedHelpers.getObjectField(a, "info"); } catch (Throwable ignored) {}
            }
        }
        if (o == null) return;
        if (intCall(o, "getLaunchWindowingMode", 0) != WINDOWING_MODE_FULLSCREEN) return;
        if (o.getLaunchDisplayId() != ext) return;
        if (info != null && pkg == null) pkg = info.packageName;
        if (pkg == null || pkg.equals(dockPkg)) return;
        if (info != null && info.applicationInfo != null
                && info.applicationInfo.category == android.content.pm.ApplicationInfo.CATEGORY_GAME) return;
        XposedHelpers.callMethod(o, "setLaunchWindowingMode", WINDOWING_MODE_FREEFORM);
        overridden = o;
        if (logged < 12) { logged++; XLog.i("[freeform] " + pkg + ": schermo intero chiesto per il monitor -> finestra"); }
    }

    /**
     * Scala 1 per le finestre libere sul monitor.
     *
     * HyperOS disegna ogni finestra libera ridotta (MiuiFreeFormActivityStack.mFreeFormScale,
     * 0.7 sullo Xiaomi 15): la scala iniziale la calcola MiuiMultiWindowUtils.getOriFreeformScale
     * con le misure dello schermo del TELEFONO anche per i task sul monitor, dove una
     * finestra al 70% e' solo piu' piccola. La scala iniziale si imposta nel costruttore
     * dello stack (setFreeformScale): li' la portiamo a 1 se il task sta sul monitor o se
     * e' l'app che abbiamo appena aperto in finestra sul monitor (il task puo' non essere
     * ancora sul display). I cambi successivi (ridimensionamento di HyperOS) non si toccano.
     */
    private static void hookScale(ClassLoader cl) {
        Class<?> st = XposedHelpers.findClassIfExists("com.android.server.wm.MiuiFreeFormActivityStack", cl);
        if (st == null) { XLog.i("[freeform] MiuiFreeFormActivityStack non trovata: scala di HyperOS invariata"); return; }
        int n = XposedBridge.hookAllConstructors(st, new XC_MethodHook() {
            @Override protected void beforeHookedMethod(MethodHookParam p) { constructing.set(Boolean.TRUE); }
            @Override protected void afterHookedMethod(MethodHookParam p) { constructing.remove(); }
        }).size();
        n += XposedBridge.hookAllMethods(st, "setFreeformScale", new XC_MethodHook() {
            @Override protected void beforeHookedMethod(MethodHookParam p) {
                if (constructing.get() == null || p.args.length != 1 || !(p.args[0] instanceof Float)) return;
                if ((Float) p.args[0] == 1f || !newOnMonitor(p.thisObject)) return;
                XLog.i("[freeform] scala iniziale " + p.args[0] + " -> 1 sul monitor");
                p.args[0] = 1f;
            }
        }).size();
        XLog.i("[freeform] scala 1 sul monitor: " + n + " hook");
        Diag.mark("freeform-scale", n >= 2);
    }

    private static final ThreadLocal<Boolean> constructing = new ThreadLocal<>();
    /** Ultima app aperta in finestra sul monitor da adjust() e quando. */
    private static volatile String lastPkg;
    private static volatile long lastAt;

    /** Lo stack nuovo e' di un task destinato al monitor? (lock del WindowManager: solo campi) */
    private static boolean newOnMonitor(Object stack) {
        int ext = ExternalDisplayGate.externalId;
        if (ext <= 0 || !ExternalDisplayGate.present || !ModuleState.enabled()) return false;
        try {
            Object task = XposedHelpers.getObjectField(stack, "mTask");
            if (task == null) return false;
            int d = displayIdOf(task);
            if (d == ext) return true;
            if (d > 0 || d == 0) return false;
            // task non ancora su un display: e' quello che abbiamo appena mandato sul monitor?
            String pkg = lastPkg;
            if (pkg == null || android.os.SystemClock.uptimeMillis() - lastAt > 3000) return false;
            Object real = XposedHelpers.getObjectField(task, "realActivity");
            return real instanceof android.content.ComponentName
                    && pkg.equals(((android.content.ComponentName) real).getPackageName());
        } catch (Throwable t) { return false; }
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
        boolean ours = options != null && options == overridden;
        if (mode != WINDOWING_MODE_UNDEFINED && mode != WINDOWING_MODE_FULLSCREEN
                && !(ours && mode == WINDOWING_MODE_FREEFORM)) return;
        // Chi chiede una modalita' precisa la ottiene, tranne lo schermo intero: SmartDock con
        // "Modalita' di avvio: fullscreen" lo chiede per ogni app (test 2), e con l'opzione
        // accesa l'utente vuole le finestre. I giochi restano a schermo intero.
        int asked = options != null ? intCall(options, "getLaunchWindowingMode", 0) : WINDOWING_MODE_UNDEFINED;
        if (ours) asked = WINDOWING_MODE_FULLSCREEN;   // cambiate da noi in overrideFullscreen
        if (asked != WINDOWING_MODE_UNDEFINED && asked != WINDOWING_MODE_FULLSCREEN) return;

        int type = intCall(activity, "getActivityType", ACTIVITY_TYPE_STANDARD);
        if (type != ACTIVITY_TYPE_UNDEFINED && type != ACTIVITY_TYPE_STANDARD) return;   // home, recenti, assistente
        String pkg = (String) XposedHelpers.getObjectField(activity, "packageName");
        if (pkg == null || pkg.equals(dockPkg)) return;
        if (isGame(activity)) return;
        if (asked == WINDOWING_MODE_FULLSCREEN) {
            // anche le opzioni, che ActivityStarter rilegge dopo calculate()
            try { XposedHelpers.callMethod(options, "setLaunchWindowingMode", WINDOWING_MODE_FREEFORM); }
            catch (Throwable t) { if (logged < 12) XLog.e("[freeform] opzioni di avvio non modificate", t); }
        }

        XposedHelpers.setIntField(result, "mWindowingMode", WINDOWING_MODE_FREEFORM);
        try { XposedHelpers.setFloatField(result, "mFreeFormScale", 1f); } catch (Throwable ignored) {}   // HyperOS
        lastPkg = pkg;
        lastAt = android.os.SystemClock.uptimeMillis();
        Rect b = (Rect) XposedHelpers.getObjectField(result, "mBounds");
        if (b != null && (b.isEmpty() || ours)) {   // chi chiedeva schermo intero: finestra grande
            Rect area = (Rect) XposedHelpers.callMethod(tda, "getBounds");
            if (area != null && !area.isEmpty()) {
                float scale = 1f;   // vedi hookScale
                int[] ua = FreeformWindows.usableArea(area.height());
                int[] v = WindowGeometry.defaultVisible(area.width(), ua[1], ua[0]);
                int[] l = WindowGeometry.logicalFor(v, scale);
                b.set(area.left + l[0], area.top + l[1], area.left + l[2], area.top + l[3]);
            }
        }
        if (logged < 12) {
            logged++;
            XLog.i("[freeform] " + pkg + " aperta in finestra sul display " + ext + " " + b
                    + (asked == WINDOWING_MODE_FULLSCREEN ? " (chiesto schermo intero)" : ""));
        }
    }

    private static boolean isGame(Object activity) {
        try {
            android.content.pm.ActivityInfo ai = (android.content.pm.ActivityInfo) XposedHelpers.getObjectField(activity, "info");
            return ai != null && ai.applicationInfo != null
                    && ai.applicationInfo.category == android.content.pm.ApplicationInfo.CATEGORY_GAME;
        } catch (Throwable t) { return false; }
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
