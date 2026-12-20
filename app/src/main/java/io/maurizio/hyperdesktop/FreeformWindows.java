/*
 * HyperDesktop Unlock
 * Copyright (c) 2026 Maurizio Laschi (the-marox)
 * SPDX-License-Identifier: MIT
 */
package io.maurizio.hyperdesktop;

import android.app.ActivityManager;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.graphics.Insets;
import android.graphics.Rect;
import android.hardware.display.DisplayManager;
import android.view.Display;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.view.WindowMetrics;

import java.util.HashMap;
import java.util.Map;

import de.robv.android.xposed.XposedHelpers;

/**
 * Comandi per le finestre delle app sul monitor (1.14.0), dal system_server.
 *
 * Sul monitor la cornice delle finestre di HyperOS (tre puntini, maniglia, bordi)
 * non risponde al mouse, ma il sistema accetta senza problemi nuove posizioni e
 * dimensioni del task (prove di dicembre 2026). Questi comandi fanno quello che la
 * cornice non permette, sulla finestra in primo piano del monitor:
 *
 *   SNAP_LEFT / SNAP_RIGHT   finestra nella meta' sinistra / destra
 *   MAXIMIZE                 finestra grande quanto il monitor, cornice visibile
 *                            (ricorda la finestra di prima); gia' ingrandita: tutto schermo
 *   RESTORE                  agganciata o ingrandita: torna com'era; finestra normale:
 *                            minimizzata (in secondo piano); da tutto schermo torna in finestra
 *
 * I limiti di una finestra libera li applica la shell di SystemUI (FreeformWindowsUi,
 * col percorso di HyperOS, cosi' cornice e ritaglio seguono); da tutto schermo a
 * finestra si passa da startActivityFromRecents. Se SystemUI non risponde, una
 * WindowContainerTransaction dal system_server come nelle prime prove.
 * Le chiamano le scorciatoie da tastiera (DesktopShortcuts: Win+frecce).
 */
final class FreeformWindows {

    enum Cmd { SNAP_LEFT, SNAP_RIGHT, MAXIMIZE, RESTORE }

    /**
     * Scala con cui HyperOS disegna le finestre libere (vedi WindowGeometry). Sul
     * monitor FreeformLaunch.hookScale la porta a 1.
     */
    static volatile float lastScale = 1f;
    /** Altezza della barra di stato del monitor, in pixel (0 se sconosciuta). */
    static volatile int topInset = 0;
    /**
     * Spazio per la cornice di HyperOS, che e' disegnata FUORI dai limiti del task: la
     * barra con i tre puntini sopra, la maniglia sotto. Nel primo test (1.14.0-test1)
     * con la finestra a y=140 i tre puntini finivano sotto la barra di stato (centro a
     * y~60 su 4K a 320 dpi: barra alta ~80 dp). In dp, convertiti con la densita' del monitor.
     */
    static final int CAPTION_TOP_DP = 80, CAPTION_BOTTOM_DP = 32;
    static volatile int captionTop = 0, captionBottom = 0;

    /** Area utile per le finestre: {top, bottom} sotto barra di stato e cornice. */
    static int[] usableArea(int dh) {
        int top = topInset + captionTop;
        int bottom = Math.max(top + WindowGeometry.MIN_SIDE, dh - captionBottom);
        return new int[] { top, bottom };
    }

    /** Finestra libera di ogni task prima di un aggancio o di "ingrandisci" (per Win+Giu'). */
    private static final Map<Integer, int[]> floating = new HashMap<>();
    /** Ultima posizione data da questi comandi a ogni task. */
    private static final Map<Integer, int[]> placed = new HashMap<>();
    /** Task messi a tutto schermo da "ingrandita" (Win+Giu' li riporta ingranditi). */
    private static final java.util.Set<Integer> fullFromMax = new java.util.HashSet<>();

    /** Thread di AltTabHooks.handler(). */
    static void perform(Cmd cmd, int displayId) {
        if (displayId <= 0) return;
        ActivityManager.RunningTaskInfo t = AltTabHooks.topTaskInfo(displayId);
        if (t == null) { XLog.i("[windows] " + cmd + ": nessuna app sul display " + displayId); return; }
        Object token = XposedHelpers.getObjectField(t, "token");
        if (token == null) { XLog.i("[windows] " + cmd + ": task " + t.taskId + " senza token"); return; }

        Rect disp = displayRect(displayId);
        if (disp == null) return;
        refreshInset(displayId);
        int[] area = usableArea(disp.height());
        int dw = disp.width(), top = area[0], dh = area[1];

        Object wc = XposedHelpers.getObjectField(XposedHelpers.getObjectField(t, "configuration"), "windowConfiguration");
        int mode = (Integer) XposedHelpers.callMethod(wc, "getWindowingMode");
        Rect cur = (Rect) XposedHelpers.callMethod(wc, "getBounds");
        boolean free = mode == FreeformLaunch.WINDOWING_MODE_FREEFORM;
        boolean full = mode == FreeformLaunch.WINDOWING_MODE_FULLSCREEN;
        if (!free && !full) { XLog.i("[windows] " + cmd + ": task " + t.taskId + " in modo " + mode + ", non gestito"); return; }
        float scale = free ? taskScale(t.taskId) : 1f;
        int[] curVisible = free && cur != null && !cur.isEmpty()
                ? WindowGeometry.visibleOf(new int[] { cur.left, cur.top, cur.right, cur.bottom }, scale) : null;
        // la finestra e' ancora dove l'hanno messa questi comandi (agganciata o ingrandita)?
        // (anche agganciata trascinandola a un bordo: FreeformWindowsUi, nella shell)
        boolean ours = curVisible != null && (WindowGeometry.near(curVisible, placed.get(t.taskId), 8)
                || snapped(curVisible, dw, dh, top));

        int[] visible;
        // agganciata a meta' o a un quarto: Win+Su / Win+Giu' passano tra meta' e quarti,
        // come su Windows (meta' -> quarto sopra/sotto, quarto -> meta' o ingrandita)
        int[] step = ours ? quarterStep(cmd, curVisible, dw, dh, top) : null;
        switch (cmd) {
            case SNAP_LEFT:  visible = WindowGeometry.half(true,  dw, dh, top); break;
            case SNAP_RIGHT: visible = WindowGeometry.half(false, dw, dh, top); break;
            case MAXIMIZE:
                if (full) { XLog.i("[windows] MAXIMIZE: task " + t.taskId + " gia' a tutto schermo"); return; }
                if (step != null) { visible = step; break; }
                visible = WindowGeometry.full(dw, dh, top);
                // gia' ingrandita: secondo Win+Su = tutto schermo vero, come il pulsante
                // del menu di HyperOS (vedi fullscreen)
                if (ours && WindowGeometry.near(curVisible, visible, 8)) {
                    fullFromMax.add(t.taskId);
                    fullscreen(t.taskId, token, displayId);
                    return;
                }
                break;
            case RESTORE:
            default:
                if (step != null) { visible = step; placed.put(t.taskId, visible); break; }
                // finestra normale (non agganciata ne' ingrandita): Win+Giu' la minimizza, come su Windows
                if (free && !ours) {
                    floating.remove(t.taskId);
                    placed.remove(t.taskId);
                    minimizeViaShell(t.taskId, displayId);
                    return;
                }
                // da tutto schermo arrivato da "ingrandita": un passo indietro, di nuovo ingrandita
                if (full && fullFromMax.remove(t.taskId)) {
                    visible = WindowGeometry.full(dw, dh, top);
                    placed.put(t.taskId, visible);
                    int[] l0 = WindowGeometry.logicalFor(visible, 1f);
                    Rect b0 = new Rect(l0[0], l0[1], l0[2], l0[3]);
                    toWindow(t.taskId, token, displayId, b0, "[windows] RESTORE: task " + t.taskId + " da tutto schermo a ingrandita " + b0);
                    return;
                }
                int[] old = floating.remove(t.taskId);
                if (free && old != null) visible = old;
                else if (free && curVisible != null) visible = WindowGeometry.centerVisible(curVisible, dw, dh, top);
                else visible = old != null ? old : WindowGeometry.defaultVisible(dw, dh, top);
        }
        if (cmd != Cmd.RESTORE) {
            if (free && curVisible != null && !ours) floating.put(t.taskId, curVisible);
            placed.put(t.taskId, visible);
        } else if (step == null) {
            placed.remove(t.taskId);
        }
        // La finestra si mette sempre a scala 1: i limiti logici sono quelli visibili.
        int[] l = WindowGeometry.logicalFor(visible, 1f);
        Rect bounds = new Rect(l[0], l[1], l[2], l[3]);
        String what = "[windows] " + cmd + ": task " + t.taskId + " modo " + mode + " " + cur + " -> " + bounds
                + " (display " + dw + "x" + disp.height() + ", area " + top + ".." + dh + ", scala " + scale + ")";
        if (free) {
            viaShell(t.taskId, token, displayId, bounds, what);
        } else {
            toWindow(t.taskId, token, displayId, bounds, what);
        }
    }

    /** Finestra esattamente a una meta', a un quarto o ingrandita. */
    private static boolean snapped(int[] cur, int dw, int dh, int top) {
        for (int z = WindowGeometry.SNAP_LEFT; z <= WindowGeometry.SNAP_BOTTOM_RIGHT; z++) {
            if (WindowGeometry.near(cur, WindowGeometry.snapRect(z, dw, dh, top), 8)) return true;
        }
        return WindowGeometry.near(cur, WindowGeometry.full(dw, dh, top), 8);
    }

    /**
     * Passi tra meta' e quarti per una finestra agganciata da questi comandi; null se la
     * finestra non e' ne' una meta' ne' un quarto (o il comando non e' Su/Giu').
     * Meta' + Su = quarto sopra, meta' + Giu' = quarto sotto; quarto sopra + Su =
     * ingrandita, quarto sopra + Giu' = meta'; quarto sotto + Su = meta' (+ Giu' = come
     * prima, torna alla finestra libera).
     */
    private static int[] quarterStep(Cmd cmd, int[] cur, int dw, int dh, int top) {
        if (cmd != Cmd.MAXIMIZE && cmd != Cmd.RESTORE) return null;
        boolean up = cmd == Cmd.MAXIMIZE;
        for (int side = 0; side < 2; side++) {
            boolean left = side == 0;
            if (WindowGeometry.near(cur, WindowGeometry.half(left, dw, dh, top), 8))
                return WindowGeometry.quarter(left, up, dw, dh, top);
            if (WindowGeometry.near(cur, WindowGeometry.quarter(left, true, dw, dh, top), 8))
                return up ? WindowGeometry.full(dw, dh, top) : WindowGeometry.half(left, dw, dh, top);
            if (WindowGeometry.near(cur, WindowGeometry.quarter(left, false, dw, dh, top), 8))
                return up ? WindowGeometry.half(left, dw, dh, top) : null;
        }
        return null;
    }

    /**
     * Manda il task in secondo piano (dietro al desktop del dock), come il pulsante
     * "finestra" del menu: la shell di SystemUI avvia la transizione TO_BACK, cosi' la
     * finestra resta libera e la sua superficie sparisce davvero. Nel test 9 la sola
     * transazione dal system_server la metteva dietro senza nasconderla: restava
     * disegnata sopra mentre il mouse arrivava alla finestra sotto.
     * Torna davanti dalla barra del dock o con Alt+Tab.
     */
    private static void minimizeViaShell(final int taskId, int displayId) {
        Intent i = new Intent(Prefs.ACTION_WINDOW)
                .putExtra(FreeformWindowsUi.EXTRA_OP, FreeformWindowsUi.OP_MINIMIZE)
                .putExtra(FreeformWindowsUi.EXTRA_TASK, taskId)
                .putExtra(FreeformWindowsUi.EXTRA_DISPLAY, displayId);
        toShell(i, new Runnable() {
            @Override public void run() { XLog.i("[windows] MINIMIZE: task " + taskId + " [shell]"); }
        }, new Runnable() {
            @Override public void run() { minimize(taskId); }
        });
    }

    /**
     * Senza la shell: come un'app che chiama moveTaskToBack (da Android 12 sta in
     * ActivityClientController). Il WindowManager avvia la sua transizione TO_BACK.
     */
    static void minimize(int taskId) {
        try {
            Object wms = wms();
            android.os.IBinder activity;
            synchronized (XposedHelpers.getObjectField(wms, "mGlobalLock")) {
                Object task = XposedHelpers.callMethod(XposedHelpers.getObjectField(wms, "mRoot"), "anyTaskForId", taskId);
                Object ar = task != null ? XposedHelpers.callMethod(task, "getTopNonFinishingActivity") : null;
                activity = ar != null ? (android.os.IBinder) XposedHelpers.getObjectField(ar, "token") : null;
            }
            if (activity == null) { XLog.i("[windows] MINIMIZE: task " + taskId + " senza attivita'"); return; }
            Object atm = XposedHelpers.callStaticMethod(
                    XposedHelpers.findClass("android.app.ActivityTaskManager", null), "getService");
            Object client = XposedHelpers.getObjectField(atm, "mActivityClientController");
            Object r = XposedHelpers.callMethod(client, "moveActivityTaskToBack", activity, true);
            XLog.i("[windows] MINIMIZE: task " + taskId + " in secondo piano [diretto, esito " + r + "]");
        } catch (Throwable e) { XLog.e("[windows] minimizzazione del task " + taskId + " fallita", e); }
    }

    /**
     * Da finestra a tutto schermo: la shell di SystemUI con la transizione del pulsante
     * "schermo intero" di HyperOS (FreeformWindowsUi.toFullscreen). Senza la shell la
     * transazione dal system_server, che nel test 9 lasciava l'app spostata in basso.
     */
    private static void fullscreen(final int taskId, final Object token, int displayId) {
        Intent i = new Intent(Prefs.ACTION_WINDOW)
                .putExtra(FreeformWindowsUi.EXTRA_OP, FreeformWindowsUi.OP_FULLSCREEN)
                .putExtra(FreeformWindowsUi.EXTRA_TASK, taskId)
                .putExtra(FreeformWindowsUi.EXTRA_DISPLAY, displayId);
        toShell(i, new Runnable() {
            @Override public void run() { XLog.i("[windows] MAXIMIZE: task " + taskId + " da ingrandita a tutto schermo [shell]"); }
        }, new Runnable() {
            @Override public void run() {
                try {
                    apply(token, FreeformLaunch.WINDOWING_MODE_FULLSCREEN, new Rect());
                    XLog.i("[windows] MAXIMIZE: task " + taskId + " da ingrandita a tutto schermo [diretto]");
                } catch (Throwable e) { XLog.e("[windows] tutto schermo non applicato", e); }
            }
        });
    }

    /**
     * Da tutto schermo a finestra: prima la shell di SystemUI con la transizione della
     * maniglia e del menu di HyperOS (FreeformWindowsUi.toWindow), che registra anche la
     * finestra libera nella shell. Se la shell non la prende, da "recenti" come prima.
     */
    private static void toWindow(final int taskId, final Object token, final int displayId, final Rect bounds, final String what) {
        Intent i = new Intent(Prefs.ACTION_WINDOW)
                .putExtra(FreeformWindowsUi.EXTRA_OP, FreeformWindowsUi.OP_WINDOW)
                .putExtra(FreeformWindowsUi.EXTRA_TASK, taskId)
                .putExtra(FreeformWindowsUi.EXTRA_DISPLAY, displayId)
                .putExtra(FreeformWindowsUi.EXTRA_BOUNDS, new Rect(bounds));
        toShell(i, new Runnable() {
            @Override public void run() { XLog.i(what + " [shell]"); }
        }, new Runnable() {
            @Override public void run() { toWindowFromRecents(taskId, token, displayId, bounds, what); }
        });
    }

    /**
     * Da tutto schermo a finestra senza la shell. Con la sola WindowContainerTransaction il task diventa
     * libero per il WindowManager ma la parte di SystemUI che gestisce le finestre libere
     * non lo registra (riceve solo un cambio di informazioni, non la transizione): niente
     * cornice ne' gesti finche' un'altra transizione non coinvolge il task (log del test 3:
     * "mFreeformTaskIdsInZOrder = []", "miuiFreeformTaskInfo is null"). Lo stesso passaggio
     * fatto da "recenti" con modo finestra (startActivityFromRecents, come la finestrella di
     * HyperOS) passa da una transizione vera; i limiti si mettono subito dopo.
     */
    private static void toWindowFromRecents(final int taskId, final Object token, int displayId, final Rect bounds, final String what) {
        try {
            android.app.ActivityOptions o = android.app.ActivityOptions.makeBasic();
            XposedHelpers.callMethod(o, "setLaunchWindowingMode", FreeformLaunch.WINDOWING_MODE_FREEFORM);
            o.setLaunchBounds(bounds);
            o.setLaunchDisplayId(displayId);
            Object atm = XposedHelpers.callStaticMethod(
                    XposedHelpers.findClass("android.app.ActivityTaskManager", null), "getService");
            Object r = XposedHelpers.callMethod(atm, "startActivityFromRecents", taskId, o.toBundle());
            XLog.i(what + " [da recenti, esito " + r + "]");
            final int display = displayId;
            AltTabHooks.handler().postDelayed(new Runnable() {
                @Override public void run() {
                    try { viaShell(taskId, token, display, bounds, "[windows] limiti dopo il passaggio a finestra: " + bounds); }
                    catch (Throwable e) { XLog.e("[windows] limiti dopo il passaggio a finestra non applicati", e); }
                }
            }, 600);
        } catch (Throwable e) {
            XLog.e("[windows] passaggio a finestra da recenti fallito, uso la transazione", e);
            apply(token, FreeformLaunch.WINDOWING_MODE_FREEFORM, bounds);
            setTaskScale(taskId, 1f);
            XLog.i(what);
        }
    }

    /**
     * Monitor scollegato: le finestre libere del monitor finiscono sul telefono con i
     * limiti del monitor, quasi tutte fuori schermo (test 6: di WhatsApp si vedeva solo la
     * barra in basso, in cima al telefono). Quelle che escono dallo schermo del telefono
     * tornano a schermo intero; da finestra a schermo intero la transazione basta.
     */
    static void onMonitorRemoved() {
        Runnable check = new Runnable() {
            @Override public void run() {
                try { fitPhone(); } catch (Throwable e) { XLog.e("[windows] finestre dopo lo scollegamento non sistemate", e); }
            }
        };
        AltTabHooks.handler().postDelayed(check, 800);
        AltTabHooks.handler().postDelayed(check, 3000);
    }

    private static void fitPhone() {
        floating.clear();
        placed.clear();
        fullFromMax.clear();
        Rect phone = displayRect(0);
        if (phone == null) return;
        for (ActivityManager.RunningTaskInfo t : AltTabHooks.appTasks(0)) {
            if (!free(t)) continue;
            Object wc = XposedHelpers.getObjectField(XposedHelpers.getObjectField(t, "configuration"), "windowConfiguration");
            Rect b = (Rect) XposedHelpers.callMethod(wc, "getBounds");
            Object token = XposedHelpers.getObjectField(t, "token");
            if (token == null) continue;
            if (b != null && !b.isEmpty() && phone.contains(b)) {
                // sul monitor non era "sempre in primo piano" (FreeformLaunch.hookOrder);
                // sul telefono la finestra torna a galleggiare sopra le app
                try {
                    Object wct = XposedHelpers.newInstance(
                            XposedHelpers.findClass("android.window.WindowContainerTransaction", null));
                    XposedHelpers.callMethod(wct, "setAlwaysOnTop", token, true);
                    applyWct(wct);
                } catch (Throwable e) { XLog.e("[windows] sempre in primo piano non ripristinato", e); }
                continue;
            }
            if (b == null || b.isEmpty()) continue;
            apply(token, FreeformLaunch.WINDOWING_MODE_FULLSCREEN, new Rect());
            XLog.i("[windows] monitor scollegato: task " + t.taskId + " " + b + " fuori dal telefono " + phone + " -> schermo intero");
        }
    }

    private static boolean free(ActivityManager.RunningTaskInfo t) {
        try {
            Object wc = XposedHelpers.getObjectField(XposedHelpers.getObjectField(t, "configuration"), "windowConfiguration");
            return (Integer) XposedHelpers.callMethod(wc, "getWindowingMode") == FreeformLaunch.WINDOWING_MODE_FREEFORM;
        } catch (Throwable e) { return false; }
    }

    // ------------------------------------------------------------------
    // scala di HyperOS del task (MiuiFreeFormActivityStack.mFreeFormScale)
    // ------------------------------------------------------------------
    /**
     * HyperOS ridimensiona le finestre libere cambiando la SCALA, non i limiti (prova
     * del test 2: dall'angolo 0.7 -> 0.496 con limiti invariati). Per mettere la finestra
     * visibile dove serve leggiamo la scala attuale e, dopo lo spostamento, la riportiamo
     * a 1 (Task.setMiuiFreeformScale, sotto il lock del WindowManager).
     */
    private static float taskScale(int taskId) {
        try {
            Object task = task(taskId);
            if (task == null) return 1f;
            Object mffms = XposedHelpers.getObjectField(XposedHelpers.getObjectField(task, "mAtmService"), "mMiuiFreeFormManagerService");
            int root = (Integer) XposedHelpers.callMethod(task, "getRootTaskId");
            Object v = XposedHelpers.callMethod(mffms, "getFreeformScale", root);
            if (v instanceof Float) return WindowGeometry.sane((Float) v);
        } catch (Throwable e) { XLog.e("[windows] scala del task " + taskId + " non letta", e); }
        return 1f;
    }

    private static void setTaskScale(int taskId, float scale) {
        try {
            Object wms = wms();
            synchronized (XposedHelpers.getObjectField(wms, "mGlobalLock")) {
                Object task = XposedHelpers.callMethod(XposedHelpers.getObjectField(wms, "mRoot"), "anyTaskForId", taskId);
                if (task != null) XposedHelpers.callMethod(task, "setMiuiFreeformScale", scale);
            }
        } catch (Throwable e) { XLog.e("[windows] scala del task " + taskId + " non impostata", e); }
    }

    private static Object task(int taskId) {
        Object wms = wms();
        synchronized (XposedHelpers.getObjectField(wms, "mGlobalLock")) {
            return XposedHelpers.callMethod(XposedHelpers.getObjectField(wms, "mRoot"), "anyTaskForId", taskId);
        }
    }

    private static Object wms() {
        return XposedHelpers.callStaticMethod(XposedHelpers.findClass("android.os.ServiceManager", null), "getService", "window");
    }

    /**
     * Limiti di una finestra libera: li applica la shell di SystemUI (FreeformWindowsUi),
     * cosi' leash e cornice seguono. Se la shell non risponde col risultato DONE, la
     * transazione dal system_server come prima.
     */
    private static void viaShell(final int taskId, final Object token, int displayId, final Rect bounds, final String what) {
        Intent i = new Intent(Prefs.ACTION_WINDOW)
                .putExtra(FreeformWindowsUi.EXTRA_TASK, taskId)
                .putExtra(FreeformWindowsUi.EXTRA_DISPLAY, displayId)
                .putExtra(FreeformWindowsUi.EXTRA_BOUNDS, new Rect(bounds));
        toShell(i, new Runnable() {
            @Override public void run() { XLog.i(what + " [shell]"); }
        }, new Runnable() {
            @Override public void run() { direct(taskId, token, bounds, what + " [diretto: la shell non l'ha preso]"); }
        });
    }

    /**
     * Broadcast ordinato a SystemUI (FreeformWindowsUi); done se la shell risponde
     * RESULT_DONE, altrimenti fallback. Entrambi sul thread di AltTabHooks.handler().
     */
    private static void toShell(Intent i, final Runnable done, final Runnable fallback) {
        Context ctx = AltTabHooks.systemContext();
        if (ctx == null) { fallback.run(); return; }
        i.setPackage("com.android.systemui");
        try {
            ctx.sendOrderedBroadcastAsUser(i, android.os.Process.myUserHandle(), null, new BroadcastReceiver() {
                @Override public void onReceive(Context c, Intent r) {
                    if (getResultCode() == FreeformWindowsUi.RESULT_DONE) done.run();
                    else fallback.run();
                }
            }, AltTabHooks.handler(), 0, null, null);
        } catch (Throwable e) {
            XLog.e("[windows] comando alla shell non inviato", e);
            fallback.run();
        }
    }

    private static void direct(int taskId, Object token, Rect bounds, String what) {
        try {
            setTaskScale(taskId, 1f);
            apply(token, -1, bounds);
            XLog.i(what);
        } catch (Throwable e) { XLog.e("[windows] limiti non applicati", e); }
    }

    /** mode < 0: lascia il modo com'e' (solo limiti). */
    private static void apply(Object token, int mode, Rect bounds) {
        Object wct = XposedHelpers.newInstance(
                XposedHelpers.findClass("android.window.WindowContainerTransaction", null));
        if (mode >= 0) XposedHelpers.callMethod(wct, "setWindowingMode", token, mode);
        if (bounds != null) XposedHelpers.callMethod(wct, "setBounds", token, bounds);
        applyWct(wct);
    }

    private static void applyWct(Object wct) {
        Object atm = XposedHelpers.callStaticMethod(
                XposedHelpers.findClass("android.app.ActivityTaskManager", null), "getService");
        Object woc = XposedHelpers.callMethod(atm, "getWindowOrganizerController");
        XposedHelpers.callMethod(woc, "applyTransaction", wct);
    }

    private static Rect displayRect(int displayId) {
        Context ctx = AltTabHooks.systemContext();
        if (ctx == null) return null;
        Display d = ctx.getSystemService(DisplayManager.class).getDisplay(displayId);
        if (d == null) return null;
        android.graphics.Point p = new android.graphics.Point();
        d.getRealSize(p);
        return new Rect(0, 0, p.x, p.y);
    }

    /**
     * Barra di stato del monitor: le finestre si mettono sotto, cosi' la cornice di
     * HyperOS (tre puntini in alto) resta visibile. Prima dal WindowState della barra
     * (DisplayPolicy.getStatusBar, dentro system_server), poi dalle WindowMetrics.
     */
    private static void refreshInset(int displayId) {
        int top = -1;
        String how = "";
        try {
            Object wms = XposedHelpers.callStaticMethod(
                    XposedHelpers.findClass("android.os.ServiceManager", null), "getService", "window");
            Object root = XposedHelpers.getObjectField(wms, "mRoot");
            Object dc = XposedHelpers.callMethod(root, "getDisplayContent", displayId);
            Object bar = dc != null ? XposedHelpers.callMethod(XposedHelpers.callMethod(dc, "getDisplayPolicy"), "getStatusBar") : null;
            if (bar != null) {
                Rect f = (Rect) XposedHelpers.callMethod(bar, "getFrame");
                if (f != null && f.top <= 0 && f.height() > 0 && f.height() < 400) { top = f.bottom; how = "barra"; }
            }
        } catch (Throwable t) { XLog.e("[windows] barra di stato da DisplayPolicy non letta", t); }
        if (top < 0) {
            try {
                Context ctx = AltTabHooks.systemContext();
                Display d = ctx.getSystemService(DisplayManager.class).getDisplay(displayId);
                if (d != null) {
                    WindowManager wm = ctx.createDisplayContext(d).getSystemService(WindowManager.class);
                    WindowMetrics m = wm.getMaximumWindowMetrics();
                    Insets i = m.getWindowInsets().getInsetsIgnoringVisibility(WindowInsets.Type.statusBars());
                    top = Math.max(0, i.top); how = "metriche";
                }
            } catch (Throwable t) { XLog.e("[windows] lettura barra di stato fallita", t); }
        }
        if (top >= 0 && top != topInset) XLog.i("[windows] barra di stato del monitor: " + top + " px (" + how + ")");
        if (top >= 0) topInset = top;
        try {
            Context ctx = AltTabHooks.systemContext();
            Display d = ctx.getSystemService(DisplayManager.class).getDisplay(displayId);
            android.util.DisplayMetrics dm = new android.util.DisplayMetrics();
            if (d != null) d.getMetrics(dm);
            float density = dm.densityDpi > 0 ? dm.densityDpi / 160f : 2f;
            int ct = Math.round(CAPTION_TOP_DP * density), cb = Math.round(CAPTION_BOTTOM_DP * density);
            if (ct != captionTop) XLog.i("[windows] spazio per la cornice: " + ct + " px sopra, " + cb + " sotto (" + dm.densityDpi + " dpi)");
            captionTop = ct; captionBottom = cb;
        } catch (Throwable t) { XLog.e("[windows] densita' del monitor non letta", t); }
    }

    /** Al collegamento e quando cambiano le impostazioni (thread handler). */
    static void refresh(int displayId) {
        if (displayId <= 0) return;
        refreshInset(displayId);
    }

    private FreeformWindows() {}
}
