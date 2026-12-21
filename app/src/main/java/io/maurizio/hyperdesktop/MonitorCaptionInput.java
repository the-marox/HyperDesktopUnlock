/*
 * HyperDesktop Unlock
 * Copyright (c) 2026 Maurizio Laschi (the-marox)
 * SPDX-License-Identifier: MIT
 */
package io.maurizio.hyperdesktop;

import android.app.ActivityManager;
import android.content.Context;
import android.graphics.PointF;
import android.hardware.display.DisplayManager;
import android.hardware.input.InputManager;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.SparseArray;
import android.view.MotionEvent;

import java.util.ArrayList;
import java.util.List;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage.LoadPackageParam;

/**
 * Opzione sperimentale (1.14.0, spenta di default): cornice delle finestre usabile
 * sul monitor (SystemUI).
 *
 * Su HyperOS 4 la cornice delle finestre libere (tre puntini, barra in alto,
 * maniglia in basso, bordi) non ha una logica sua: le superfici della cornice sono
 * solo disegno, e tocchi e clic li interpreta un unico "gesture monitor" di input,
 * "MultiTaskSwitch", creato da MulWinSwitchEventController.createEventReceiver con
 * il Context di SystemUI, cioe' SOLO per il display 0 (il telefono). Sul monitor
 * nessuno ascolta: il clic arriva alla cornice ma non succede niente. Non c'e' alcun
 * filtro sul mouse: col mouse sullo schermo del telefono la cornice funziona.
 * (Analisi del codice di Miui-WindowManager-Shell.jar, OS4.0.8.0.XOCEUXM, dic. 2026.)
 *
 * Il rimedio fa per il monitor quello che AOSP fa per ogni display
 * (DesktopModeWindowDecorViewModel, monitor "caption-touch" per display):
 *  1. quando SystemUI crea la cornice di un task sul monitor, aggiungiamo un
 *     EventReceiver "MultiTaskSwitch" per quel display nella stessa SparseArray
 *     (mEventReceiversByDisplay), con lo stesso tipo di oggetto, cosi' gli eventi
 *     finiscono negli stessi gestori della cornice;
 *  2. getInputMonitor() e getNewEventFromLast() leggono sempre la chiave 0: li
 *     facciamo rispondere col monitor del display da cui arriva l'evento in corso;
 *  3. la ricerca della finestra toccata (findActiveMiuiFreeformTask) scorre i task
 *     liberi di TUTTI i display: la limitiamo a quelli del display dell'evento.
 *     Questo corregge anche il difetto opposto visto nelle prove: un dito sullo
 *     schermo del telefono spostava una finestra del monitor.
 */
final class MonitorCaptionInput {

    private static final String PKG = "com.android.wm.shell.multitasking.";
    private static final String CONTROLLER = PKG + "miuimultiwinswitch.miuiwindowdecor.MulWinSwitchEventController";
    private static final String VIEW_MODEL = PKG + "miuimultiwinswitch.miuiwindowdecor.MulWinSwitchDecorViewModel";
    private static final String GESTURES   = PKG + "miuifreeform.MiuiFreeformModeGestureHandler";
    private static final String REPOSITORY = PKG + "common.taskmanager.MultiTaskingTaskRepository";
    private static final String MONITOR_NAME = "MultiTaskSwitch";

    private static Class<?> receiverClass;
    /** Display dell'ultimo evento ricevuto dai monitor della cornice (thread principale della shell). */
    private static volatile int eventDisplay = 0;
    /** Ora (uptime) dell'ultimo evento arrivato da un display esterno. */
    private static volatile long monitorEventAt;
    /** Istanza di MultiTaskingDisplayInfo della shell (per le misure dei display esterni). */
    private static volatile Object displayInfo;
    /** Profondita' delle chiamate in cui le misure restano quelle del telefono (aree calde). */
    private static final ThreadLocal<int[]> phoneMeasures = new ThreadLocal<int[]>() {
        @Override protected int[] initialValue() { return new int[1]; }
    };
    /** Le misure del monitor valgono fino a questo tempo dall'ultimo evento sul monitor. */
    private static final long MONITOR_GESTURE_MS = 1500;
    /** Display a cui limitare la ricerca della finestra, -1 = nessun filtro (solo durante la ricerca). */
    private static int filterDisplay = -1;
    private static Thread filterThread;
    private static boolean listening;
    private static int logged;

    static void hook(LoadPackageParam lp) {
        ClassLoader cl = lp.classLoader;
        Class<?> ctl = XposedHelpers.findClassIfExists(CONTROLLER, cl);
        Class<?> vm  = XposedHelpers.findClassIfExists(VIEW_MODEL, cl);
        receiverClass = XposedHelpers.findClassIfExists(CONTROLLER + "$EventReceiver", cl);
        if (ctl == null || vm == null || receiverClass == null) {
            XLog.i("[caption] classi della cornice HyperOS non trovate: opzione non disponibile");
            Diag.mark("caption", false);
            return;
        }
        int n = 0;

        // 1. un monitor per il display del task, quando nasce la sua cornice
        n += XposedBridge.hookAllMethods(vm, "createWindowDecoration", new XC_MethodHook() {
            @Override protected void afterHookedMethod(MethodHookParam p) {
                if (!active()) return;
                try {
                    ActivityManager.RunningTaskInfo t = null;
                    for (Object a : p.args) if (a instanceof ActivityManager.RunningTaskInfo) { t = (ActivityManager.RunningTaskInfo) a; break; }
                    if (t == null) return;
                    int d = XposedHelpers.getIntField(t, "displayId");
                    if (d <= 0) return;
                    Context ctx = (Context) XposedHelpers.getObjectField(p.thisObject, "mContext");
                    Object controller = XposedHelpers.callStaticMethod(XposedHelpers.findClass(CONTROLLER, ctl.getClassLoader()), "getInstance");
                    ensureReceiver(controller, ctx, d);
                } catch (Throwable t) { if (logged++ < 5) XLog.e("[caption] creazione monitor fallita", t); }
            }
        }).size();

        // smontaggio: SystemUI toglie il suo monitor quando non restano cornici
        n += XposedBridge.hookAllMethods(ctl, "removeEventReceiver", new XC_MethodHook() {
            @Override protected void afterHookedMethod(MethodHookParam p) {
                try { removeAll(p.thisObject); } catch (Throwable t) { XLog.e("[caption] rimozione monitor fallita", t); }
            }
        }).size();

        // 2. display dell'evento in corso
        n += XposedBridge.hookAllMethods(receiverClass, "onInputEvent", new XC_MethodHook() {
            @Override protected void beforeHookedMethod(MethodHookParam p) {
                Object e = p.args.length > 0 ? p.args[0] : null;
                if (e instanceof MotionEvent) {
                    try {
                        MotionEvent me = (MotionEvent) e;
                        int d = (Integer) XposedHelpers.callMethod(e, "getDisplayId");
                        if (d > 0 && active() && statusBarGesture(d, me)) {
                            // gesto della tendina del monitor: la cornice non lo vede
                            XposedHelpers.callMethod(p.thisObject, "finishInputEvent", e, false);
                            p.setResult(null);
                            return;
                        }
                        eventDisplay = d;
                        if (d > 0) monitorEventAt = SystemClock.uptimeMillis();
                    } catch (Throwable t) { if (logged++ < 5) XLog.e("[caption] evento del monitor non controllato", t); }
                }
            }
        }).size();
        n += XposedBridge.hookAllMethods(ctl, "getInputMonitor", new XC_MethodHook() {
            @Override protected void afterHookedMethod(MethodHookParam p) {
                Object r = receiverFor(p.thisObject);
                if (r != null) p.setResult(XposedHelpers.getObjectField(r, "mInputMonitor"));
            }
        }).size();
        n += XposedBridge.hookAllMethods(ctl, "getNewEventFromLast", new XC_MethodHook() {
            @Override protected void afterHookedMethod(MethodHookParam p) {
                Object r = receiverFor(p.thisObject);
                if (r == null || p.args.length < 2) return;
                try {
                    PointF last = (PointF) XposedHelpers.callMethod(r, "getLastPoint");
                    long now = SystemClock.uptimeMillis();
                    MotionEvent ev = MotionEvent.obtain(now, now, (Integer) p.args[0], last.x, last.y, (Integer) p.args[1]);
                    XposedHelpers.callMethod(ev, "setDisplayId", eventDisplay);
                    p.setResult(ev);
                } catch (Throwable t) { if (logged++ < 5) XLog.e("[caption] evento dal monitor fallito", t); }
            }
        }).size();

        // 3. ricerca della finestra limitata al display dell'evento
        Class<?> gh = XposedHelpers.findClassIfExists(GESTURES, cl);
        Class<?> repo = XposedHelpers.findClassIfExists(REPOSITORY, cl);
        if (gh != null && repo != null) {
            n += XposedBridge.hookAllMethods(gh, "findActiveMiuiFreeformTask", new XC_MethodHook() {
                @Override protected void beforeHookedMethod(MethodHookParam p) {
                    if (!active()) return;
                    filterDisplay = eventDisplay;
                    filterThread = Thread.currentThread();
                }
                @Override protected void afterHookedMethod(MethodHookParam p) {
                    filterDisplay = -1;
                    filterThread = null;
                }
            }).size();
            n += XposedBridge.hookAllMethods(repo, "getFreeformTasksInZOrder", new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam p) {
                    int d = filterDisplay;
                    if (d < 0 || filterThread != Thread.currentThread() || !(p.getResult() instanceof List)) return;
                    try { p.setResult(onDisplay(p.thisObject, (List<?>) p.getResult(), d)); }
                    catch (Throwable t) { if (logged++ < 5) XLog.e("[caption] filtro per display fallito", t); }
                }
            }).size();
        }
        // 4. niente "PIN" (finestra a bolla) sul monitor: HyperOS decide se il trascinamento
        //    esce dallo schermo con le misure del TELEFONO (MultiTaskingDisplayInfo, 1200x2670
        //    nel test 2), quindi sul monitor ogni trascinamento oltre x~1200 finiva in bolla,
        //    e la bolla veniva messa nella regione del telefono.
        Class<?> ctlr = XposedHelpers.findClassIfExists(PKG + "miuifreeform.MiuiFreeformModeController", cl);
        if (ctlr != null) {
            n += XposedBridge.hookAllMethods(ctlr, "isEnterPin", new XC_MethodHook() {
                @Override protected void beforeHookedMethod(MethodHookParam p) {
                    if (!active() || p.args.length == 0 || p.args[0] == null) return;
                    try {
                        Object ti = XposedHelpers.callMethod(p.args[0], "getTaskInfo");
                        if (ti != null && XposedHelpers.getIntField(ti, "displayId") > 0) p.setResult(false);
                    } catch (Throwable ignored) {}
                }
            }).size();
        }
        // 5. misure del monitor durante i gesti sul monitor (vedi monitorMeasures)
        n += monitorMeasures(cl);
        // 6. menu dei tre puntini sul display del task (vedi menuOnTaskDisplay)
        n += menuOnTaskDisplay(cl);
        XLog.i("[caption] cornice delle finestre sul monitor: " + n + " hook");
        Diag.mark("caption", n >= 6);
    }

    private static final StatusBarGestureFilter barFilter = new StatusBarGestureFilter();
    /** Altezza della barra di stato per display (px), letta a ogni DOWN. */
    private static final android.util.SparseIntArray barHeights = new android.util.SparseIntArray();
    private static volatile Context shellContext;
    private static int barLogged;

    /**
     * Un gesto che inizia nella barra di stato del monitor e' della tendina del monitor:
     * non lo passiamo alla cornice. Il monitor di input della cornice riceve tutti gli
     * eventi del display, e la shell rubava il puntatore o lavorava mentre la tendina
     * scendeva: la tendina non scendeva o scattava all'inizio (segnalazione di mau,
     * 20 dic. 2026, solo con la cornice sul monitor accesa).
     */
    private static boolean statusBarGesture(int d, MotionEvent e) {
        int action = e.getActionMasked();
        int bar = barHeights.get(d, -1);
        if (bar < 0 || action == MotionEvent.ACTION_DOWN) {
            // la shell puo' non conoscere la barra (o darla bassa: 96 px invece di 140 nel
            // report del 21 dic.): vince la misura piu' alta tra shell e finestre del display
            bar = Math.max(statusBarHeight(d), metricsBarHeight(d));
            if (bar <= 0) bar = fallbackBarHeight(d);
            barHeights.put(d, bar);
        }
        // una finestra finita sotto la barra resta afferrabile: il clic e' della sua cornice
        float x = e.getX(), y = e.getY();
        if (bar > 0 && y >= 0 && y < bar && action != MotionEvent.ACTION_MOVE
                && action != MotionEvent.ACTION_UP && action != MotionEvent.ACTION_CANCEL
                && windowAt(d, x, y)) {
            bar = 0;
        }
        boolean skip = barFilter.skip(d, action, y, bar);
        if (skip && action == MotionEvent.ACTION_DOWN && barLogged++ < 5) {
            XLog.i("[caption] gesto dalla barra di stato del display " + d + " (y=" + (int) e.getY() + " < " + bar + "): lasciato alla tendina");
        }
        return skip;
    }

    /** C'e' una finestra libera del display sotto il punto (limiti visibili, scala inclusa)? */
    private static boolean windowAt(int d, float x, float y) {
        try {
            Object shell = XposedHelpers.callStaticMethod(
                    XposedHelpers.findClass(FreeformWindowsUi.CONTROLLER, receiverClass.getClassLoader()), "getInstance");
            Object repo = XposedHelpers.callMethod(shell, "getMultiTaskingTaskRepository");
            Object ids = XposedHelpers.callMethod(repo, "getFreeformTasksInZOrder");
            if (!(ids instanceof List)) return false;
            for (Object id : (List<?>) ids) {
                Object info = XposedHelpers.callMethod(repo, "getMiuiFreeformTaskInfo", (Integer) id);
                if (info == null) continue;
                Object ti = XposedHelpers.callMethod(info, "getTaskInfo");
                if (ti == null || XposedHelpers.getIntField(ti, "displayId") != d) continue;
                android.graphics.Rect b = (android.graphics.Rect) XposedHelpers.callMethod(info, "getBounds");
                if (b == null) continue;
                float sc = FreeformWindowsUi.scaleOf(info, ti);
                sc = Float.isNaN(sc) ? 1f : WindowGeometry.sane(sc);
                int[] v = WindowGeometry.visibleOf(new int[] { b.left, b.top, b.right, b.bottom }, sc);
                if (x >= v[0] && x < v[2] && y >= v[1] && y < v[3]) return true;
            }
        } catch (Throwable t) { if (logged++ < 5) XLog.e("[caption] finestre sotto la barra non lette", t); }
        return false;
    }

    /** Altezza della barra di stato del display (px) per i limiti delle finestre, 0 se sconosciuta. */
    static int barHeight(int d) {
        int bar = barHeights.get(d, -1);
        if (bar < 0) {
            bar = Math.max(statusBarHeight(d), metricsBarHeight(d));
            if (bar > 0) barHeights.put(d, bar);
        }
        return Math.max(bar, 0);
    }

    /** Barra di stato del display dalle WindowMetrics (inset statusBars), 0 se sconosciuta. */
    private static int metricsBarHeight(int d) {
        try {
            Context c = shellContext;
            DisplayManager dm = c != null ? c.getSystemService(DisplayManager.class) : null;
            android.view.Display disp = dm != null ? dm.getDisplay(d) : null;
            if (disp == null) return 0;
            android.view.WindowManager wm = c.createDisplayContext(disp).getSystemService(android.view.WindowManager.class);
            android.graphics.Insets i = wm.getMaximumWindowMetrics().getWindowInsets()
                    .getInsetsIgnoringVisibility(android.view.WindowInsets.Type.statusBars());
            return i.top > 0 && i.top < 400 ? i.top : 0;
        } catch (Throwable t) { return 0; }
    }

    /** 48 dp con la densita' del monitor, se nessuno conosce la barra. */
    private static int fallbackBarHeight(int d) {
        try {
            Context c = shellContext;
            DisplayManager dm = c != null ? c.getSystemService(DisplayManager.class) : null;
            android.view.Display disp = dm != null ? dm.getDisplay(d) : null;
            if (disp == null) return 0;
            android.util.DisplayMetrics m = new android.util.DisplayMetrics();
            disp.getRealMetrics(m);
            return Math.round(48 * m.density);
        } catch (Throwable t) { return 0; }
    }

    private static final String DISPLAY_INFO = PKG + "common.MultiTaskingDisplayInfo";

    /**
     * HyperOS calcola i limiti delle finestre libere (dove puo' finire una finestra
     * lasciata dopo uno spostamento, la larghezza massima nel ridimensionamento, il
     * tutto schermo dalla maniglia, il lato per la finestrella) con i metodi statici di
     * MultiTaskingDisplayInfo, che leggono un solo DisplayLayout statico aggiornato
     * SOLO per il display 0 (updateDisplayLayout). Sul monitor quindi ogni finestra
     * lasciata veniva rimessa "dentro lo schermo" del telefono: tornava a x=340, nella
     * parte sinistra (log del test 2: Rect(1826,641-3026,2561) -> Rect(340,488-1540,2408)).
     *
     * Mentre il gesto in corso arriva dal monitor, quei metodi rispondono con il
     * DisplayLayout del monitor, preso dalla stessa classe (getCorrectDisplayLayout,
     * che HyperOS ha gia' ma non usa qui). Le aree calde (trascinamento ai bordi per lo
     * schermo diviso) restano con le misure del telefono, come prima: su un display
     * esterno non sappiamo cosa farebbero.
     */
    private static int monitorMeasures(ClassLoader cl) {
        final Class<?> info = XposedHelpers.findClassIfExists(DISPLAY_INFO, cl);
        if (info == null) {
            XLog.i("[caption] MultiTaskingDisplayInfo non trovata: i limiti delle finestre restano del telefono");
            return 0;
        }
        int n = XposedBridge.hookAllConstructors(info, new XC_MethodHook() {
            @Override protected void afterHookedMethod(MethodHookParam p) { displayInfo = p.thisObject; }
        }).size();
        n += hookStatic(info, "getDisplayWidth", new MonitorValue() {
            @Override Object value(Object layout, Object[] args) { return XposedHelpers.callMethod(layout, "width"); }
        });
        n += hookStatic(info, "getDisplayHeight", new MonitorValue() {
            @Override Object value(Object layout, Object[] args) { return XposedHelpers.callMethod(layout, "height"); }
        });
        n += hookStatic(info, "getDisplayLayout", new MonitorValue() {
            @Override Object value(Object layout, Object[] args) {
                try { return XposedHelpers.newInstance(layout.getClass(), layout); } // copia: nessuno tocca quella vera
                catch (Throwable t) { return null; }
            }
        });
        MonitorValue movable = new MonitorValue() {
            @Override Object value(Object layout, Object[] args) {
                Object r = XposedHelpers.callStaticMethod(info, "getMovableBounds", args[0], layout);
                // la shell non conosce la barra di stato del monitor: senza questo una finestra
                // trascinata in alto finiva sotto la barra, coperta e non piu' afferrabile
                if (r instanceof android.graphics.Rect) {
                    android.graphics.Rect m = (android.graphics.Rect) r;
                    int bar = barHeight(monitorDisplay());
                    if (bar > 0 && m.top < bar && m.bottom > bar) m.top = bar;
                }
                return r;
            }
        };
        n += hookStatic(info, "getMovableBounds", movable, Context.class);
        n += hookStatic(info, "getPinMovableBounds", movable, Context.class);

        // aree calde: misure del telefono come prima
        Class<?> hot = findHotAreaController(cl);
        if (hot != null) {
            XC_MethodHook phone = new XC_MethodHook() {
                @Override protected void beforeHookedMethod(MethodHookParam p) { phoneMeasures.get()[0]++; }
                @Override protected void afterHookedMethod(MethodHookParam p) { phoneMeasures.get()[0]--; }
            };
            int h = 0;
            for (java.lang.reflect.Method m : hot.getDeclaredMethods()) {
                if (java.lang.reflect.Modifier.isAbstract(m.getModifiers())) continue;
                try { XposedBridge.hookMethod(m, phone); h++; } catch (Throwable ignored) {}
            }
            XLog.i("[caption] aree calde " + hot.getName() + ": " + h + " metodi con le misure del telefono");
        } else {
            XLog.i("[caption] aree calde non trovate: useranno le misure del monitor");
        }
        XLog.i("[caption] limiti delle finestre col monitor: " + n + " hook");
        return n;
    }

    /** Valore calcolato sul DisplayLayout del monitor; null = lascia rispondere HyperOS. */
    private abstract static class MonitorValue {
        abstract Object value(Object layout, Object[] args);
    }

    private static int hookStatic(Class<?> cls, String name, final MonitorValue v, Class<?>... params) {
        java.lang.reflect.Method m = XposedHelpers.findMethodExactIfExists(cls, name, (Object[]) params);
        if (m == null) {
            XLog.i("[caption] " + name + " non trovato");
            return 0;
        }
        XposedBridge.hookMethod(m, new XC_MethodHook() {
            @Override protected void beforeHookedMethod(MethodHookParam p) {
                Object layout = monitorLayout();
                if (layout == null) return;
                try {
                    Object r = v.value(layout, p.args);
                    if (r != null) p.setResult(r);
                } catch (Throwable t) { if (logged++ < 5) XLog.e("[caption] misure del monitor fallite (" + name + ")", t); }
            }
        });
        return 1;
    }

    private static volatile int forcedDisplay = -1;
    private static volatile long forcedUntil;

    /**
     * Misure del display indicato per i prossimi MONITOR_GESTURE_MS, qualunque sia
     * l'ultimo evento: per i comandi delle finestre (FreeformWindowsUi), che spostano una
     * finestra del monitor senza gesti.
     */
    static void forceMonitorMeasures(int displayId) {
        if (displayId <= 0) return;
        forcedDisplay = displayId;
        forcedUntil = SystemClock.uptimeMillis() + MONITOR_GESTURE_MS;
    }

    /** Display delle misure del monitor in uso (stessa scelta di monitorLayout). */
    private static int monitorDisplay() {
        return forcedDisplay > 0 && SystemClock.uptimeMillis() < forcedUntil ? forcedDisplay : eventDisplay;
    }

    /** Il DisplayLayout del monitor se il gesto in corso arriva dal monitor, altrimenti null. */
    private static Object monitorLayout() {
        if (phoneMeasures.get()[0] > 0) return null;
        long now = SystemClock.uptimeMillis();
        int d;
        if (forcedDisplay > 0 && now < forcedUntil && ModuleState.enabled()) {
            d = forcedDisplay;
        } else {
            d = eventDisplay;
            if (d <= 0 || !active()) return null;
            if (now - monitorEventAt > MONITOR_GESTURE_MS) return null;
        }
        Object di = displayInfo;
        if (di == null) return null;
        Object layout = null;
        try { layout = XposedHelpers.callMethod(di, "getCorrectDisplayLayout", d); }
        catch (Throwable t) {
            try { layout = XposedHelpers.callMethod(XposedHelpers.getObjectField(di, "mDisplayController"), "getDisplayLayout", d); }
            catch (Throwable ignored) {}
        }
        if (layout == null) return null;
        try {
            // getCorrectDisplayLayout ripiega sul layout del telefono se non conosce il display
            if (layout == XposedHelpers.getStaticObjectField(di.getClass(), "mDisplayLayout")) return null;
        } catch (Throwable ignored) {}
        if (!loggedLayout) {
            loggedLayout = true;
            try {
                XLog.i("[caption] limiti delle finestre: misure del display " + d + " "
                        + XposedHelpers.callMethod(layout, "width") + "x" + XposedHelpers.callMethod(layout, "height"));
            } catch (Throwable ignored) {}
        }
        return layout;
    }
    private static boolean loggedLayout;

    /** Altezza della barra di stato sul display, dal DisplayLayout della shell (0 se sconosciuta). */
    static int statusBarHeight(int displayId) {
        Object di = displayInfo;
        if (di == null) return 0;
        try {
            Object layout = XposedHelpers.callMethod(di, "getCorrectDisplayLayout", displayId);
            if (layout == XposedHelpers.getStaticObjectField(di.getClass(), "mDisplayLayout")) return 0;
            Object r = XposedHelpers.callMethod(layout, "stableInsets");
            return r instanceof android.graphics.Rect ? Math.max(0, ((android.graphics.Rect) r).top) : 0;
        } catch (Throwable t) { return 0; }
    }

    /** MultiTaskingHotAreaController: il pacchetto non e' noto, lo cerchiamo dai campi delle classi vicine. */
    private static Class<?> findHotAreaController(ClassLoader cl) {
        String simple = "MultiTaskingHotAreaController";
        String[] guesses = {
                PKG + "common." + simple, PKG + "common.hotarea." + simple, PKG + "hotarea." + simple,
                PKG + "common.hotarea.controller." + simple, PKG + "miuifreeform." + simple,
        };
        for (String g : guesses) {
            Class<?> c = XposedHelpers.findClassIfExists(g, cl);
            if (c != null) return c;
        }
        String[] owners = {
                PKG + "miuifreeform.MiuiFreeformModeMoveHandler", PKG + "miuifreeform.MiuiFreeformModeGestureHandler",
                PKG + "miuifreeform.MiuiFreeformModeController", PKG + "miuifreeform.MiuiFreeformModeResizeHandler",
        };
        for (String o : owners) {
            Class<?> c = XposedHelpers.findClassIfExists(o, cl);
            for (; c != null && c != Object.class; c = c.getSuperclass()) {
                for (java.lang.reflect.Field f : c.getDeclaredFields()) {
                    if (f.getType().getSimpleName().equals(simple)) return f.getType();
                }
            }
        }
        return null;
    }

    private static final String DOT = PKG + "miuimultiwinswitch.miuiwindowdecor.decoration.MiuiDecorationDot";
    /** Display del task mentre MiuiDecorationDot.addWindow crea il menu (0 = nessuno). */
    private static final ThreadLocal<int[]> menuDisplay = new ThreadLocal<int[]>() {
        @Override protected int[] initialValue() { return new int[1]; }
    };

    /**
     * Il menu dei tre puntini (MiuiDecorationDot.addWindow, layer "Caption Menu of
     * Task=N") viene creato con Display e configurazione del task, ma il suo layer e'
     * attaccato con mRootTDAOrganizer.attachToDisplayArea(0, ...): uno 0 scritto nel
     * codice, quindi sotto l'area del TELEFONO. Sul monitor il menu si apriva (log del
     * test 3: menuOpen=true, layerStack=0) ma non si vedeva ne' si poteva toccare.
     * Mentre gira addWindow, l'attacco va al display del task se la sua area esiste.
     */
    private static int menuOnTaskDisplay(ClassLoader cl) {
        Class<?> dot = XposedHelpers.findClassIfExists(DOT, cl);
        if (dot == null) {
            XLog.i("[caption] MiuiDecorationDot non trovata: menu dei tre puntini invariato");
            return 0;
        }
        Class<?> org = null;
        try { org = XposedHelpers.findField(dot, "mRootTDAOrganizer").getType(); } catch (Throwable ignored) {}
        if (org == null || org.isInterface()) org = XposedHelpers.findClassIfExists("com.android.wm.shell.RootTaskDisplayAreaOrganizer", cl);
        if (org == null) {
            XLog.i("[caption] RootTaskDisplayAreaOrganizer non trovato: menu dei tre puntini invariato");
            return 0;
        }
        int n = XposedBridge.hookAllMethods(dot, "addWindow", new XC_MethodHook() {
            @Override protected void beforeHookedMethod(MethodHookParam p) {
                int d = 0;
                if (active()) {
                    try {
                        Object ti = XposedHelpers.getObjectField(p.thisObject, "mRunningTaskInfo");
                        if (ti != null) d = XposedHelpers.getIntField(ti, "displayId");
                    } catch (Throwable ignored) {}
                }
                menuDisplay.get()[0] = Math.max(d, 0);
            }
            @Override protected void afterHookedMethod(MethodHookParam p) { menuDisplay.get()[0] = 0; }
        }).size();
        n += XposedBridge.hookAllMethods(org, "attachToDisplayArea", new XC_MethodHook() {
            @Override protected void beforeHookedMethod(MethodHookParam p) {
                int d = menuDisplay.get()[0];
                if (d <= 0 || p.args.length < 2 || !(p.args[0] instanceof Integer) || (Integer) p.args[0] != 0) return;
                if (displayAreaLeash(p.thisObject, d) == null) {
                    if (logged++ < 5) XLog.i("[caption] area del display " + d + " sconosciuta: menu lasciato al telefono");
                    return;
                }
                p.args[0] = d;
                if (menuLogged++ < 3) XLog.i("[caption] menu dei tre puntini attaccato al display " + d);
            }
        }).size();
        XLog.i("[caption] menu dei tre puntini sul display del task: " + n + " hook");
        return n;
    }
    private static int menuLogged;

    /** Leash dell'area dei task del display, se l'organizer la conosce. */
    private static Object displayAreaLeash(Object organizer, int displayId) {
        try { return XposedHelpers.callMethod(organizer, "getDisplayAreaLeash", displayId); }
        catch (Throwable ignored) {}
        try {
            SparseArray<?> leashes = (SparseArray<?>) XposedHelpers.getObjectField(organizer, "mLeashes");
            return leashes.get(displayId);
        } catch (Throwable ignored) {}
        return null;
    }

    private static boolean active() {
        return ModuleState.enabled() && Prefs.monitorCaption();
    }

    /** Il monitor del display dell'evento in corso, se e' uno nostro (display esterno). */
    private static Object receiverFor(Object controller) {
        int d = eventDisplay;
        if (d <= 0) return null;
        try {
            SparseArray<?> sa = (SparseArray<?>) XposedHelpers.getObjectField(controller, "mEventReceiversByDisplay");
            return sa.get(d);
        } catch (Throwable t) { return null; }
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static void ensureReceiver(Object controller, Context ctx, int displayId) {
        shellContext = ctx;
        SparseArray sa = (SparseArray) XposedHelpers.getObjectField(controller, "mEventReceiversByDisplay");
        dropRemovedDisplays(sa, ctx);
        if (sa.indexOfKey(displayId) >= 0) return;
        InputManager im = ctx.getSystemService(InputManager.class);
        if (im == null) return;
        Object mon = XposedHelpers.callMethod(im, "monitorGestureInput", MONITOR_NAME, displayId);
        if (mon == null) return;
        Object ch = XposedHelpers.callMethod(mon, "getInputChannel");
        Looper looper = Looper.myLooper() != null ? Looper.myLooper() : Looper.getMainLooper();
        Object r = XposedHelpers.newInstance(receiverClass, controller, mon, ch, looper);
        sa.put(displayId, r);
        listenForRemovals(ctx, controller, looper);
        XLog.i("[caption] monitor della cornice creato per il display " + displayId);
    }

    /** Toglie i monitor dei display esterni che non esistono piu'. */
    private static void dropRemovedDisplays(SparseArray<?> sa, Context ctx) {
        DisplayManager dm = ctx.getSystemService(DisplayManager.class);
        for (int i = sa.size() - 1; i >= 0; i--) {
            int d = sa.keyAt(i);
            if (d > 0 && (dm == null || dm.getDisplay(d) == null)) dispose(sa, d);
        }
    }

    private static void removeAll(Object controller) {
        SparseArray<?> sa = (SparseArray<?>) XposedHelpers.getObjectField(controller, "mEventReceiversByDisplay");
        for (int i = sa.size() - 1; i >= 0; i--) {
            int d = sa.keyAt(i);
            if (d > 0) dispose(sa, d);
        }
    }

    private static void dispose(SparseArray<?> sa, int displayId) {
        Object r = sa.get(displayId);
        sa.remove(displayId);
        barFilter.reset(displayId);
        barHeights.delete(displayId);
        if (r != null) {
            try { XposedHelpers.callMethod(r, "dispose"); } catch (Throwable ignored) {}
            XLog.i("[caption] monitor della cornice rimosso per il display " + displayId);
        }
    }

    private static void listenForRemovals(Context ctx, final Object controller, Looper looper) {
        if (listening) return;
        DisplayManager dm = ctx.getSystemService(DisplayManager.class);
        if (dm == null) return;
        dm.registerDisplayListener(new DisplayManager.DisplayListener() {
            @Override public void onDisplayAdded(int id) {}
            @Override public void onDisplayChanged(int id) {}
            @Override public void onDisplayRemoved(int id) {
                if (id <= 0) return;
                try {
                    SparseArray<?> sa = (SparseArray<?>) XposedHelpers.getObjectField(controller, "mEventReceiversByDisplay");
                    dispose(sa, id);
                } catch (Throwable t) { XLog.e("[caption] rimozione monitor fallita", t); }
            }
        }, new Handler(looper));
        listening = true;
    }

    /** I task della lista che stanno sul display indicato (quelli sconosciuti restano). */
    private static List<Object> onDisplay(Object repo, List<?> ids, int displayId) {
        List<Object> out = new ArrayList<>(ids.size());
        for (Object id : ids) {
            int d = displayId;
            try {
                Object info = XposedHelpers.callMethod(repo, "getMiuiFreeformTaskInfo", (Integer) id);
                Object ti = info != null ? XposedHelpers.callMethod(info, "getTaskInfo") : null;
                if (ti != null) d = XposedHelpers.getIntField(ti, "displayId");
            } catch (Throwable ignored) {}
            if (d == displayId) out.add(id);
        }
        return out;
    }

    private MonitorCaptionInput() {}
}
