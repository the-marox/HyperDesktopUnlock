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
import android.hardware.display.DisplayManager;
import android.os.Handler;
import android.os.Looper;
import android.util.DisplayMetrics;
import android.view.Display;
import android.view.SurfaceControl;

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

    static final String EXTRA_TASK = "task", EXTRA_BOUNDS = "bounds", EXTRA_DISPLAY = "display", EXTRA_OP = "op";
    /** Operazioni (EXTRA_OP): senza = porta ai limiti EXTRA_BOUNDS. */
    static final String OP_MINIMIZE = "minimize", OP_FULLSCREEN = "fullscreen", OP_WINDOW = "window";
    static final int RESULT_DONE = 1;

    static final String CONTROLLER = "com.android.wm.shell.dagger.MultiTaskingControllerImpl";
    static final String INFO_CHANGE = "miui.app.MiuiFreeFormManager$MiuiFreeFormInfoChange";
    /** Tipo di animazione di HyperOS per portare la finestra a un rettangolo (applyFreeformAvoidAnimation). */
    private static final int ANIM_TO_BOUNDS = 12;

    private static final String ANIMATION = "com.android.wm.shell.multitasking.miuifreeform.MiuiFreeformModeAnimation";
    private static final String REPOSITORY = "com.android.wm.shell.multitasking.common.taskmanager.MultiTaskingTaskRepository";
    /** WindowManager.TRANSIT_TO_BACK. */
    private static final int TRANSIT_TO_BACK = 4;
    /** Tipo di transizione di HyperOS "da tutto schermo a finestra" dal menu (MulWinSwitchAnimStarter). */
    private static final int TYPE_TO_FREEFORM = 11100;
    private static final String CLICKS = "com.android.wm.shell.multitasking.miuimultiwinswitch.miuiwindowdecor.handlemenu.MiuiCaptionClickListener";

    private static ClassLoader cl;
    static Context appContext;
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
                    appContext = ctx;
                    ctx.registerReceiver(RECEIVER, new IntentFilter(Prefs.ACTION_WINDOW),
                            Prefs.PERMISSION_APPLY, null, Context.RECEIVER_EXPORTED);
                    registered = true;
                    XLog.i("[windows] comandi delle finestre pronti in SystemUI");
                } catch (Throwable t) { XLog.e("[windows] registrazione in SystemUI fallita", t); }
            }
        });
        hookSplitButtons();
        hookFreeformButton();
        hookOrientation();
        hookFirstScale();
        FreeformResize.hook(cl);
        FreeformSnap.hook(cl);
    }

    /** Task info (MiuiFreeformModeTaskInfo) tra gli argomenti, null se non c'e'. */
    private static Object infoArg(Object[] args) {
        for (Object a : args) {
            if (a != null && a.getClass().getSimpleName().equals("MiuiFreeformModeTaskInfo")) return a;
        }
        return null;
    }

    private static int displayOf(Object info) {
        try {
            Object ti = XposedHelpers.callMethod(info, "getTaskInfo");
            return ti != null ? XposedHelpers.getIntField(ti, "displayId") : -1;
        } catch (Throwable t) { return -1; }
    }

    /**
     * Finestre nuove "grandi come il telefono" (test 7): il modulo apre la finestra
     * orizzontale (2304x1436 sul 4K), ma HyperOS la crede verticale
     * (MiuiFreeFormStackInfo.isLandcapeFreeform=false); quando l'app e' pronta
     * (onTaskStateChanged) MiuiFreeformModeAnimation.adjustFreeformOrientationIfNeed ->
     * startFreeformOrientationChangeShellTransition la "ruota" ricalcolando scala e limiti
     * con le misure del telefono: 1200x1920 al 61%. Sui display esterni il cambio di
     * orientamento della finestra non parte: restano limiti e scala chiesti dal modulo.
     */
    private static void hookOrientation() {
        Class<?> anim = XposedHelpers.findClassIfExists(ANIMATION, cl);
        if (anim == null) return;
        XC_MethodHook skip = new XC_MethodHook() {
            @Override protected void beforeHookedMethod(MethodHookParam p) {
                if (!ModuleState.enabled()) return;
                Object info = infoArg(p.args);
                if (info == null || displayOf(info) <= 0) return;
                Class<?> r = ((java.lang.reflect.Method) p.method).getReturnType();
                if (r == void.class) p.setResult(null);
                else if (r == boolean.class) p.setResult(false);
                else return;
                if (orientationLogged++ < 5) XLog.i("[windows] rotazione della finestra di HyperOS saltata sul display " + displayOf(info) + " (" + p.method.getName() + ")");
            }
        };
        int n = 0;
        for (java.lang.reflect.Method m : anim.getDeclaredMethods()) {
            String name = m.getName();
            boolean target = name.equals("startFreeformOrientationChangeShellTransition")
                    || name.equals("adjustFreeformOrientationIfNeed")
                    || name.startsWith("lambda$startFreeformOrientationChangeShellTransition");
            if (!target) continue;
            boolean hasInfo = false;
            for (Class<?> c : m.getParameterTypes()) if (c.getSimpleName().equals("MiuiFreeformModeTaskInfo")) hasInfo = true;
            if (!hasInfo) continue;
            try { de.robv.android.xposed.XposedBridge.hookMethod(m, skip); n++; } catch (Throwable ignored) {}
        }
        XLog.i("[windows] rotazione delle finestre sul monitor bloccata: " + n + " hook");
    }
    private static int orientationLogged;

    /**
     * La shell riceve le finestre nuove del monitor con la scala di HyperOS 0.7 (calcolata
     * col telefono). Ogni volta che una finestra del monitor entra nella sua lista la
     * rimettiamo a scala 1 agli stessi limiti col percorso di toBounds.
     *
     * Fino alla 1.16.0 la correzione si faceva una volta sola per numero di task: un'app
     * riaperta dal dock col task ancora vivo (stesso id, finestra libera nuova) restava al
     * 70%, con le scritte piccole (30 dic 2026, impostazioni del modulo e YT Morphe). Ora
     * si ricorda l'oggetto MiuiFreeformModeTaskInfo gia' sistemato, che la shell crea nuovo
     * per ogni finestra, e si riprova qualche volta se la finestra non e' ancora pronta.
     */
    private static final java.util.Map<Integer, Object> scaled = new java.util.HashMap<>();
    private static final long[] FIRST_SCALE_DELAYS = {300, 700, 1500};
    private static int firstScaleLogged;

    private static void hookFirstScale() {
        Class<?> repo = XposedHelpers.findClassIfExists(REPOSITORY, cl);
        if (repo == null) return;
        int n = de.robv.android.xposed.XposedBridge.hookAllMethods(repo, "addFreeformTaskToTop", new XC_MethodHook() {
            @Override protected void afterHookedMethod(final MethodHookParam p) {
                if (!ModuleState.enabled() || !Prefs.freeformLaunch()) return;
                Integer id = null;
                for (Object a : p.args) if (a instanceof Integer) { id = (Integer) a; break; }
                if (id == null) return;
                Looper looper = Looper.myLooper();
                if (looper == null) return;
                final int taskId = id;
                final Handler h = new Handler(looper);
                h.postDelayed(new Runnable() {
                    int attempt;
                    @Override public void run() {
                        try {
                            if (firstScale(taskId)) return;
                        } catch (Throwable t) { if (logged++ < 5) XLog.e("[windows] scala 1 della finestra nuova fallita", t); return; }
                        if (++attempt < FIRST_SCALE_DELAYS.length) h.postDelayed(this, FIRST_SCALE_DELAYS[attempt]);
                        else if (firstScaleLogged++ < 8) XLog.i("[windows] task " + taskId + ": finestra non pronta, scala lasciata a HyperOS");
                    }
                }, FIRST_SCALE_DELAYS[0]);
            }
        }).size();
        XLog.i("[windows] scala 1 per le finestre nuove del monitor: " + n + " hook");
    }

    /** true = fatto o niente da fare; false = finestra non ancora pronta, riprovare. */
    private static boolean firstScale(final int taskId) {
        Object shell = XposedHelpers.callStaticMethod(XposedHelpers.findClass(CONTROLLER, cl), "getInstance");
        Object info = XposedHelpers.callMethod(XposedHelpers.callMethod(shell, "getMultiTaskingTaskRepository"),
                "getMiuiFreeformTaskInfo", taskId);
        if (info == null) return false;
        Object old = scaled.get(taskId);
        if (old == info) return true;                          // questa finestra e' gia' sistemata
        final int d = displayOf(info);
        if (d < 0) return false;
        if (d == 0) return true;                               // telefono: scala di HyperOS
        Object ti = XposedHelpers.callMethod(info, "getTaskInfo");
        float scale = scaleOf(info, ti);
        Rect b = boundsOf(ti);
        // Finestra che torna sul monitor (cavo staccato e ricollegato, 30 dic 2026): HyperOS
        // la rimette con limiti da telefono (720x1792) e disegnata al 70%, anche se la shell
        // legge gia' scala 1. Si riporta dove stava sul monitor, col percorso di toBounds
        // che rifa' anche la scala della superficie.
        Rect back = old != null ? previousBounds(old, taskId, d) : null;
        if (firstScaleLogged++ < 24) XLog.i("[windows] task " + taskId + " nella shell sul display " + d + ", scala " + scale
                + ", limiti " + b + (back != null ? ", torna a " + back : ""));
        // Anche con scala 1: un'app gia' aperta sul telefono (31 dic 2026, Brave) entra nella
        // shell con scala 1 ma la superficie resta al 70% lasciato dalla transizione.
        Rect target = back != null ? back : b;
        if (target == null || target.isEmpty()) return false;
        if (!toBounds(shell, taskId, d, new Rect(target))) return false;
        remember(taskId, info);
        Looper looper = Looper.myLooper();
        if (looper != null) for (long ms : SURFACE_CHECKS) {
            final Object window = info;
            new Handler(looper).postDelayed(new Runnable() {
                @Override public void run() { fullSizeSurface(taskId, window, d); }
            }, ms);
        }
        return true;
    }

    /** La transizione di apertura puo' finire dopo firstScale e rimettere la superficie al 70%. */
    private static final long[] SURFACE_CHECKS = {700, 1500};

    /** Superficie di una finestra del monitor a grandezza piena, se la shell la crede a scala 1. */
    private static void fullSizeSurface(int taskId, Object window, int d) {
        try {
            if (!ModuleState.enabled()) return;
            Object shell = XposedHelpers.callStaticMethod(XposedHelpers.findClass(CONTROLLER, cl), "getInstance");
            Object info = XposedHelpers.callMethod(XposedHelpers.callMethod(shell, "getMultiTaskingTaskRepository"),
                    "getMiuiFreeformTaskInfo", taskId);
            if (info != window || displayOf(info) != d) return;   // chiusa, a tutto schermo o sul telefono
            Object ti = XposedHelpers.callMethod(info, "getTaskInfo");
            Rect b = boundsOf(ti);
            if (scaleOf(info, ti) != 1f || b == null || b.isEmpty()) return;
            Object leash = XposedHelpers.callMethod(info, "getLeash");
            if (!(leash instanceof SurfaceControl) || !((SurfaceControl) leash).isValid()) return;
            SurfaceControl.Transaction t = new SurfaceControl.Transaction();
            t.setScale((SurfaceControl) leash, 1f, 1f);
            t.setCrop((SurfaceControl) leash, new Rect(0, 0, b.width(), b.height()));
            t.apply();
        } catch (Throwable e) { if (logged++ < 5) XLog.e("[windows] superficie della finestra non riportata a scala 1", e); }
    }

    /** Ultimi limiti del monitor dati da toBounds a ogni task: {display, l, t, r, b}. */
    private static final java.util.Map<Integer, int[]> monitorBounds = new java.util.HashMap<>();

    /** Dove stava il task sul display d prima di lasciarlo (vecchia finestra della shell o toBounds). */
    private static Rect previousBounds(Object oldInfo, int taskId, int d) {
        try {
            if (displayOf(oldInfo) == d) {
                Rect r = boundsOf(XposedHelpers.callMethod(oldInfo, "getTaskInfo"));
                if (r != null && !r.isEmpty()) return r;
            }
        } catch (Throwable ignored) {}
        int[] m = monitorBounds.get(taskId);
        return m != null && m[0] == d ? new Rect(m[1], m[2], m[3], m[4]) : null;
    }

    private static Rect boundsOf(Object taskInfo) {
        try {
            Object wc = XposedHelpers.getObjectField(XposedHelpers.getObjectField(taskInfo, "configuration"), "windowConfiguration");
            Rect r = (Rect) XposedHelpers.callMethod(wc, "getBounds");
            return r != null ? new Rect(r) : null;
        } catch (Throwable t) { return null; }
    }

    private static void remember(int taskId, Object info) {
        if (scaled.size() > 64) scaled.clear();
        scaled.put(taskId, info);
    }

    /**
     * Pulsante "finestra" del menu dei tre puntini: su una finestra gia' libera HyperOS
     * non fa niente di visibile. Sul monitor diventa "minimizza": la finestra va in
     * secondo piano con una transizione TO_BACK avviata dalla shell (come il clic sul
     * dock), e torna dal dock o con Alt+Tab.
     */
    private static void hookFreeformButton() {
        Class<?> clicks = XposedHelpers.findClassIfExists(CLICKS, cl);
        if (clicks == null) return;
        int n = de.robv.android.xposed.XposedBridge.hookAllMethods(clicks, "handleFreeformClicked", new XC_MethodHook() {
            @Override protected void beforeHookedMethod(MethodHookParam p) {
                if (!ModuleState.enabled()) return;
                Object dc = null;
                for (Object a : p.args) if (a != null && !(a instanceof android.view.View)) dc = a;
                if (dc == null) return;
                try {
                    Object ti = XposedHelpers.getObjectField(dc, "mRunningTaskInfo");
                    int d = XposedHelpers.getIntField(ti, "displayId");
                    if (d <= 0) return;
                    Object wc = XposedHelpers.getObjectField(XposedHelpers.getObjectField(ti, "configuration"), "windowConfiguration");
                    if ((Integer) XposedHelpers.callMethod(wc, "getWindowingMode") != FreeformLaunch.WINDOWING_MODE_FREEFORM) return;
                    if (!minimize(ti)) return;
                    closeMenu(dc);
                    p.setResult(null);
                } catch (Throwable t) { if (logged++ < 5) XLog.e("[windows] minimizza dal menu fallito", t); }
            }
        }).size();
        XLog.i("[windows] pulsante finestra del menu = minimizza sul monitor: " + n + " hook");
    }

    /** Win+Giu' dal system_server: stessa strada del pulsante del menu. */
    private static boolean minimizeTask(Object shell, int taskId) {
        Object info = XposedHelpers.callMethod(XposedHelpers.callMethod(shell, "getMultiTaskingTaskRepository"),
                "getMiuiFreeformTaskInfo", taskId);
        if (info == null) {
            XLog.i("[windows] task " + taskId + " non e' una finestra libera per la shell, niente minimizza");
            return false;
        }
        return minimize(XposedHelpers.callMethod(info, "getTaskInfo"));
    }

    private static boolean minimize(Object taskInfo) {
        Object token = XposedHelpers.getObjectField(taskInfo, "token");
        int taskId = XposedHelpers.getIntField(taskInfo, "taskId");
        Object wct = XposedHelpers.newInstance(XposedHelpers.findClass("android.window.WindowContainerTransaction", cl));
        // una finestra "sempre in primo piano" resta sopra alle altre anche in fondo alla
        // lista (test 10): prima si toglie, poi va in fondo, sotto la home del dock
        try { XposedHelpers.callMethod(wct, "setAlwaysOnTop", token, false); }
        catch (Throwable t) { if (logged++ < 5) XLog.e("[windows] setAlwaysOnTop non disponibile", t); }
        XposedHelpers.callMethod(wct, "reorder", token, false);
        Object shell = XposedHelpers.callStaticMethod(XposedHelpers.findClass(CONTROLLER, cl), "getInstance");
        Object ctl = XposedHelpers.callMethod(shell, "getMiuiFreeformModeController");
        try {
            Object transitions = XposedHelpers.getObjectField(ctl, "mTransitions");
            XposedHelpers.callMethod(transitions, "startTransition", TRANSIT_TO_BACK, wct, null);
            XLog.i("[windows] shell: task " + taskId + " minimizzato");
            return true;
        } catch (Throwable t) {
            if (logged++ < 5) XLog.e("[windows] transizione per minimizzare non avviata, uso la coda", t);
        }
        XposedHelpers.callMethod(XposedHelpers.getObjectField(ctl, "mSyncQueue"), "queue", wct);
        XLog.i("[windows] shell: task " + taskId + " minimizzato (coda)");
        return true;
    }

    /**
     * Pulsanti "schermo diviso" (sopra/sotto) del menu dei tre puntini: su una finestra
     * libera del monitor HyperOS la mette nello schermo diviso del TELEFONO (geometria
     * del display 0), quindi finiva troppo in alto o in basso. Sul monitor diventano la
     * meta' sinistra / destra, come Win+frecce. (MiuiCaptionClickListener.onClick ->
     * handleSplitLeftOrTopClicked / handleSplitRightOrBottomClicked(View, MiuiDecorationController).)
     */
    private static void hookSplitButtons() {
        Class<?> clicks = XposedHelpers.findClassIfExists(CLICKS, cl);
        if (clicks == null) { XLog.i("[windows] pulsanti dello schermo diviso non trovati"); return; }
        int n = 0;
        n += de.robv.android.xposed.XposedBridge.hookAllMethods(clicks, "handleSplitLeftOrTopClicked", splitHook(true)).size();
        n += de.robv.android.xposed.XposedBridge.hookAllMethods(clicks, "handleSplitRightOrBottomClicked", splitHook(false)).size();
        XLog.i("[windows] pulsanti dello schermo diviso sul monitor: " + n + " hook");
    }

    private static XC_MethodHook splitHook(final boolean left) {
        return new XC_MethodHook() {
            @Override protected void beforeHookedMethod(MethodHookParam p) {
                if (!ModuleState.enabled() || p.args.length < 2 || p.args[1] == null) return;
                try {
                    Object dc = p.args[1];
                    Object ti = XposedHelpers.getObjectField(dc, "mRunningTaskInfo");
                    int d = XposedHelpers.getIntField(ti, "displayId");
                    if (d <= 0) return;
                    Object wc = XposedHelpers.getObjectField(XposedHelpers.getObjectField(ti, "configuration"), "windowConfiguration");
                    if ((Integer) XposedHelpers.callMethod(wc, "getWindowingMode") != FreeformLaunch.WINDOWING_MODE_FREEFORM) return;
                    int taskId = XposedHelpers.getIntField(ti, "taskId");
                    int[] area = usableArea(d);
                    if (area == null) return;
                    int[] v = WindowGeometry.half(left, area[0], area[2], area[1]);
                    Object shell = XposedHelpers.callStaticMethod(XposedHelpers.findClass(CONTROLLER, cl), "getInstance");
                    if (!toBounds(shell, taskId, d, new Rect(v[0], v[1], v[2], v[3]))) return;
                    closeMenu(dc);
                    p.setResult(null);
                } catch (Throwable t) { if (logged++ < 5) XLog.e("[windows] pulsante dello schermo diviso sul monitor fallito", t); }
            }
        };
    }

    private static void closeMenu(Object dc) {
        try { XposedHelpers.callMethod(dc, "closeHandleMenu", true, false); return; } catch (Throwable ignored) {}
        try { XposedHelpers.callMethod(dc, "closeHandleMenu"); } catch (Throwable ignored) {}
    }

    /**
     * Area per le finestre sul display, come FreeformWindows.usableArea nel system_server:
     * {larghezza, alto, basso}, sotto la barra di stato e lo spazio della cornice di HyperOS.
     */
    static int[] usableArea(int displayId) {
        if (appContext == null) return null;
        DisplayManager dm = appContext.getSystemService(DisplayManager.class);
        Display disp = dm != null ? dm.getDisplay(displayId) : null;
        if (disp == null) return null;
        DisplayMetrics m = new DisplayMetrics();
        disp.getRealMetrics(m);
        float dp = m.densityDpi / 160f;
        int bar = MonitorCaptionInput.statusBarHeight(displayId);
        int top = bar + Math.round(FreeformWindows.CAPTION_TOP_DP * dp);
        int bottom = Math.max(top + WindowGeometry.MIN_SIDE, m.heightPixels - Math.round(FreeformWindows.CAPTION_BOTTOM_DP * dp));
        return new int[] { m.widthPixels, top, bottom };
    }

    private static final BroadcastReceiver RECEIVER = new BroadcastReceiver() {
        @Override public void onReceive(Context c, Intent i) {
            if (!isOrderedBroadcast() || !ModuleState.enabled()) return;
            final int taskId = i.getIntExtra(EXTRA_TASK, -1);
            final int displayId = i.getIntExtra(EXTRA_DISPLAY, -1);
            final Rect bounds = i.getParcelableExtra(EXTRA_BOUNDS);
            final String op = i.getStringExtra(EXTRA_OP);
            final boolean needsBounds = op == null || OP_WINDOW.equals(op);
            if (taskId < 0 || (needsBounds && (bounds == null || bounds.isEmpty()))) return;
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
                        boolean ok;
                        if (OP_MINIMIZE.equals(op)) ok = minimizeTask(shell, taskId);
                        else if (OP_FULLSCREEN.equals(op)) ok = toFullscreen(shell, taskId);
                        else if (OP_WINDOW.equals(op)) ok = toWindow(shell, taskId, displayId, bounds);
                        else ok = toBounds(shell, taskId, displayId, bounds);
                        if (ok) code = RESULT_DONE;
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

    /**
     * Da finestra a tutto schermo come il pulsante "schermo intero" del menu dei tre
     * puntini (MiuiCaptionClickListener.handleFullscreenClicked):
     * MulWinSwitchAnimStarter.switchFreeformToFullscreen(RunningTaskInfo) -> transizione
     * 11108 della shell, che riposiziona e ritaglia la superficie. Con la transazione
     * mandata dal system_server (test 9) l'app restava spostata di ~300 px con una banda nera.
     */
    private static boolean toFullscreen(Object shell, int taskId) {
        Object info = XposedHelpers.callMethod(XposedHelpers.callMethod(shell, "getMultiTaskingTaskRepository"),
                "getMiuiFreeformTaskInfo", taskId);
        if (info == null) {
            XLog.i("[windows] task " + taskId + " non e' una finestra libera per la shell, niente tutto schermo");
            return false;
        }
        Object ti = XposedHelpers.callMethod(info, "getTaskInfo");
        Object starter = XposedHelpers.callMethod(shell, "getMulWinSwitchStarter");
        XposedHelpers.callMethod(starter, "switchFreeformToFullscreen", ti);
        XLog.i("[windows] shell: task " + taskId + " a tutto schermo");
        return true;
    }

    /**
     * Da tutto schermo a finestra come la maniglia e il menu di HyperOS:
     * MulWinSwitchTransition.startToFreeform(MultiTaskingTaskInfo, 11100, limiti). E' la
     * transizione della shell che registra la finestra libera (onTaskStateChanged 2): il
     * passaggio da "recenti" del test 9 la lasciava sconosciuta alla shell. La scala la
     * sceglie HyperOS con le misure del telefono; poco dopo la rimettiamo a 1 ai limiti
     * chiesti, con toBounds.
     */
    private static boolean toWindow(final Object shell, final int taskId, final int displayId, final Rect bounds) {
        Object repo = XposedHelpers.callMethod(shell, "getMultiTaskingTaskRepository");
        Object mti = XposedHelpers.callMethod(repo, "getMultiTaskingTaskInfo", taskId);
        if (mti == null) {
            XLog.i("[windows] task " + taskId + " sconosciuto alla shell, niente passaggio a finestra");
            return false;
        }
        MonitorCaptionInput.forceMonitorMeasures(displayId);
        Object tr = XposedHelpers.callMethod(shell, "getMulWinSwitchTransition");
        XposedHelpers.callMethod(tr, "startToFreeform", mti, TYPE_TO_FREEFORM, new Rect(bounds));
        XLog.i("[windows] shell: task " + taskId + " da tutto schermo a finestra " + bounds);
        final Looper looper = Looper.myLooper();
        if (looper != null) {
            final Handler h = new Handler(looper);
            Runnable fix = new Runnable() {
                int tries;
                @Override public void run() {
                    try {
                        if (toBounds(shell, taskId, displayId, bounds)) return;
                    } catch (Throwable t) { if (logged++ < 5) XLog.e("[windows] limiti dopo il passaggio a finestra non applicati", t); return; }
                    if (++tries < 3) h.postDelayed(this, 500);
                }
            };
            h.postDelayed(fix, 700);
        }
        return true;
    }

    /** Sul thread principale della shell. false = la shell non conosce la finestra. */
    static boolean toBounds(Object shell, int taskId, int displayId, Rect bounds) {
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
        // L'animazione 12 di HyperOS sposta la finestra ma non tocca il ritaglio della leash
        // (nata per spostare finestre della stessa misura) e il WindowManager non lo rifa'
        // fuori da una sync: la finestra restava larga com'era (1200 nel test 6) e l'app,
        // gia' impaginata ai nuovi limiti, usciva tagliata. Ritaglio alla misura logica nuova,
        // come fa HyperOS nella rotazione; di nuovo a fine animazione.
        final Object leash = XposedHelpers.callMethod(info, "getLeash");
        final int w = bounds.width(), h = bounds.height();
        crop(leash, w, h);
        Looper looper = Looper.myLooper();
        if (looper != null) new Handler(looper).postDelayed(new Runnable() {
            @Override public void run() { crop(leash, w, h); }
        }, 450);
        if (monitorBounds.size() > 64) monitorBounds.clear();
        monitorBounds.put(taskId, new int[] { displayId, bounds.left, bounds.top, bounds.right, bounds.bottom });
        XLog.i("[windows] shell: task " + taskId + " -> " + bounds + " (scala " + scale + " -> 1)");
        return true;
    }

    private static void crop(Object leash, int w, int h) {
        if (!(leash instanceof SurfaceControl) || !((SurfaceControl) leash).isValid()) return;
        try {
            SurfaceControl.Transaction t = new SurfaceControl.Transaction();
            t.setCrop((SurfaceControl) leash, new Rect(0, 0, w, h));
            t.apply();
        } catch (Throwable e) { if (logged++ < 5) XLog.e("[windows] ritaglio della finestra fallito", e); }
    }

    /** Scala di HyperOS della finestra per la shell; NaN se sconosciuta (si rimanda 1). */
    static float scaleOf(Object info, Object taskInfo) {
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
