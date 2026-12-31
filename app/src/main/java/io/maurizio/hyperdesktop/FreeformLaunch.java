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
        hookDockStart(cl);
    }
    private static volatile int orderLogged;

    /**
     * App gia' aperta riaperta dal dock (1.16.2). SmartDock senza Shizuku rilancia l'intent
     * principale; il sistema riusa il task e lo mette primo nell'ordine del WindowManager
     * (report del test 2), ma sul monitor la finestra resta disegnata sotto. In Android 17
     * TaskDisplayArea.assignRootTaskOrdering assegna i livelli delle superfici dei task solo
     * mentre costruisce una transizione della shell: se la transizione non arriva in fondo,
     * l'ordine vero e quello disegnato restano diversi. Dopo ogni avvio dal dock, a
     * transizioni finite, riassegniamo i livelli dall'ordine vero, con lo stesso metodo.
     */
    private static void hookDockStart(ClassLoader cl) {
        Class<?> atms = XposedHelpers.findClassIfExists("com.android.server.wm.ActivityTaskManagerService", cl);
        int n = atms == null ? 0 : XposedBridge.hookAllMethods(atms, "startActivity", new XC_MethodHook() {
            @Override protected void beforeHookedMethod(MethodHookParam p) {
                if (!enabled || !ModuleState.enabled() || !fromDock(p.args)) return;
                try { fixDockBounds(p.args); }
                catch (Throwable t) { if (boundsErrors++ < 4) XLog.e("[freeform] limiti chiesti dal dock non controllati", t); }
            }
            @Override protected void afterHookedMethod(MethodHookParam p) {
                if (!enabled || p.hasThrowable() || !ModuleState.enabled() || !fromDock(p.args)) return;
                try {
                    int ext = ExternalDisplayGate.externalId;
                    if (ext <= 0 || !ExternalDisplayGate.present) return;
                    AltTabHooks.handler().postDelayed(() -> restack(ext, 0), RESTACK_MS);
                } catch (Throwable t) { if (restackErrors++ < 4) XLog.e("[freeform] avvio dal dock non controllato", t); }
            }
        }).size();
        XLog.i("[freeform] app riaperte dal dock davanti alle altre: " + n + " hook");
        Diag.mark("freeform-front", n > 0);
    }

    private static final String KEY_BOUNDS = "android:activity.launchBounds";
    private static final String KEY_DISPLAY = "android.activity.launchDisplayId";
    private static volatile int boundsLogged, boundsErrors;

    /**
     * Finestre "a forma di telefono" (30 dic 2026): dopo aver ricollegato il monitor
     * SmartDock calcola i limiti di avvio con lo schermo del telefono. Li riportiamo in
     * proporzione sul monitor nelle opzioni, prima che il sistema le legga: vale sia per
     * i task nuovi sia per quelli gia' aperti. Fuori dal lock del WindowManager.
     */
    private static void fixDockBounds(Object[] args) {
        int ext = ExternalDisplayGate.externalId;
        if (ext <= 0 || !ExternalDisplayGate.present) return;
        android.os.Bundle o = null;
        for (Object a : args) if (a instanceof android.os.Bundle) o = (android.os.Bundle) a;
        if (o == null || o.getInt(KEY_DISPLAY, ext) != ext) return;
        Object v = o.getParcelable(KEY_BOUNDS);
        if (!(v instanceof Rect)) return;
        Rect r = (Rect) v;
        android.graphics.Point phone = new android.graphics.Point(), mon = new android.graphics.Point();
        long id = android.os.Binder.clearCallingIdentity();
        try {
            android.hardware.display.DisplayManager dm = AltTabHooks.systemContext()
                    .getSystemService(android.hardware.display.DisplayManager.class);
            android.view.Display dp = dm.getDisplay(0), de = dm.getDisplay(ext);
            if (dp == null || de == null) return;
            dp.getRealSize(phone);
            de.getRealSize(mon);
        } finally { android.os.Binder.restoreCallingIdentity(id); }
        int[] n = WindowGeometry.fromPhone(new int[] { r.left, r.top, r.right, r.bottom }, phone.x, phone.y, mon.x, mon.y);
        Rect to = n != null ? new Rect(n[0], n[1], n[2], n[3]) : null;
        if (to != null) o.putParcelable(KEY_BOUNDS, to);
        if (boundsLogged++ < 20) XLog.i("[freeform] limiti chiesti dal dock: " + r
                + (to != null ? ", misure del telefono " + phone.x + "x" + phone.y + " -> " + to : ""));
    }

    private static final int RESTACK_MS = 80;
    private static final int RESTACK_TRIES = 25;   // circa 2 secondi
    private static volatile int restackLogged, restackErrors;

    /** Il pacchetto chiamante e' il primo argomento String di startActivity. */
    private static boolean fromDock(Object[] args) {
        for (Object a : args) if (a instanceof String) return a.equals(dockPkg);
        return false;
    }

    /** Livelli delle superfici dei task del monitor = ordine del WindowManager (thread di AltTabHooks). */
    private static void restack(int ext, int attempt) {
        try {
            if (!enabled || !ModuleState.enabled() || !ExternalDisplayGate.present || ExternalDisplayGate.externalId != ext) return;
            Object wms = XposedHelpers.callStaticMethod(
                    XposedHelpers.findClass("android.os.ServiceManager", null), "getService", "window");
            String before, after;
            boolean busy;
            synchronized (XposedHelpers.getObjectField(wms, "mGlobalLock")) {
                Object dc = XposedHelpers.callMethod(XposedHelpers.getObjectField(wms, "mRoot"), "getDisplayContent", ext);
                if (dc == null) return;
                Object tda = XposedHelpers.callMethod(dc, "getDefaultTaskDisplayArea");
                Object tc = XposedHelpers.getObjectField(tda, "mTransitionController");
                busy = Boolean.TRUE.equals(XposedHelpers.callMethod(tc, "isPlaying"))
                        || XposedHelpers.getObjectField(tc, "mCollectingTransition") != null;
                // durante una transizione le superfici sono della shell: si aspetta la fine
                if (busy && attempt < RESTACK_TRIES) {
                    AltTabHooks.handler().postDelayed(() -> restack(ext, attempt + 1), RESTACK_MS);
                    return;
                }
                before = layers(tda);
                try (android.view.SurfaceControl.Transaction t = new android.view.SurfaceControl.Transaction()) {
                    XposedHelpers.setBooleanField(tc, "mBuildingTransitionLayers", true);
                    try {
                        // anche i livelli che il WindowManager crede gia' giusti
                        XposedHelpers.setBooleanField(tc, "mBuildingFinishLayers", true);
                        XposedHelpers.callMethod(tda, "assignRootTaskOrdering", t);
                    } finally {
                        XposedHelpers.setBooleanField(tc, "mBuildingFinishLayers", false);
                        XposedHelpers.setBooleanField(tc, "mBuildingTransitionLayers", false);
                    }
                    t.apply();
                }
                after = layers(tda);
            }
            if (restackLogged < 30) {
                restackLogged++;
                XLog.i("[freeform] clic sul dock: livelli dal basso" + before + (after.equals(before) ? " (riapplicati)" : " ->" + after)
                        + ", attesa " + attempt + (busy ? ", transizione ancora in corso" : ""));
            }
        } catch (Throwable t) { if (restackErrors++ < 4) XLog.e("[freeform] livelli delle finestre non riassegnati", t); }
    }

    /** "task=livello" dei figli della TaskDisplayArea, dal piu' basso nell'ordine vero. */
    private static String layers(Object tda) {
        StringBuilder sb = new StringBuilder();
        for (Object c : (java.util.List<?>) XposedHelpers.getObjectField(tda, "mChildren"))
            sb.append(' ').append(intCall(c, "getRootTaskId", -1)).append('=').append(XposedHelpers.getIntField(c, "mLastLayer"));
        return sb.toString();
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
