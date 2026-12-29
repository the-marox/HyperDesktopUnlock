/*
 * HyperDesktop Unlock
 * Copyright (c) 2026 Maurizio Laschi (the-marox)
 * SPDX-License-Identifier: MIT
 */
package io.maurizio.hyperdesktop;

import android.app.PendingIntent;
import android.content.Context;
import android.hardware.display.DisplayManager;
import android.os.Bundle;
import android.os.SystemClock;
import android.view.Display;
import android.view.MotionEvent;
import android.view.View;

import java.lang.reflect.Method;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage.LoadPackageParam;

/**
 * App di una notifica aperta sullo schermo dove sta la tendina (SystemUI, 1.15.3).
 *
 * Toccando una notifica nella tendina del monitor l'app si apriva sul telefono:
 * SystemUI manda il PendingIntent della notifica con le opzioni di avvio per il display
 * principale. ActivityStarter (system_server) apre dove dicono le opzioni
 * (launchDisplayId) e, se l'app e' gia' aperta altrove, sposta li' il suo task: basta
 * quindi correggere il display nelle opzioni.
 *
 * Tre punti:
 *  1. la finestra della tendina (NotificationShadeWindowView): ogni DOWN/UP dice su quale
 *     display l'utente la sta usando (0 = telefono);
 *  2. StatusBarNotificationActivityStarter.startNotificationIntent (AOSP): la riga toccata
 *     dice il display anche quando l'avvio arriva tardi. Se HyperOS usa un'altra classe
 *     resta il punto 1;
 *  3. PendingIntent.sendAndReturnResult, da cui passano tutti i send(): se e' un'Activity
 *     e i punti 1-2 dicono "monitor", launchDisplayId diventa il monitor.
 *
 * Vale anche per i pulsanti delle notifiche che aprono un'app. Non si toccano la tendina
 * del telefono, i PendingIntent che non aprono Activity (rispondi, segna come letto) e
 * gli avvii a schermo intero decisi dal sistema (chiamate, sveglie).
 */
final class NotificationLaunch {

    /** Chiave di ActivityOptions.setLaunchDisplayId (KEY_LAUNCH_DISPLAY_ID, privata). */
    private static final String KEY_DISPLAY = "android.activity.launchDisplayId";

    private static final String[] SHADE_WINDOW = {
            "com.android.systemui.shade.NotificationShadeWindowView",
            "com.android.systemui.statusbar.phone.NotificationShadeWindowView",
    };
    private static final String STARTER = "com.android.systemui.statusbar.phone.StatusBarNotificationActivityStarter";

    private static final NotificationDisplay where = new NotificationDisplay();
    /** Display della riga mentre startNotificationIntent manda il PendingIntent. */
    private static final ThreadLocal<Integer> rowDisplay = new ThreadLocal<>();
    /** Avvio a schermo intero deciso dal sistema in corso su questo thread. */
    private static final ThreadLocal<Boolean> fullScreen = new ThreadLocal<>();
    private static int errors, logged;

    static void hook(LoadPackageParam lp) {
        int touch = hookTouch(lp.classLoader);
        int row = hookStarter(lp.classLoader);
        int send = hookSend();
        XLog.i("[notif] app delle notifiche sul display della tendina: tocco " + touch
                + ", riga " + row + ", avvio " + send + " hook");
        Diag.mark("notif-launch", send > 0 && (touch > 0 || row > 0));
    }

    private static int hookTouch(ClassLoader cl) {
        for (String cn : SHADE_WINDOW) {
            Class<?> c = XposedHelpers.findClassIfExists(cn, cl);
            if (c == null) continue;
            // solo se dichiarato qui: quello ereditato e' di tutte le ViewGroup
            for (Method m : c.getDeclaredMethods()) {
                Class<?>[] pt = m.getParameterTypes();
                if (!m.getName().equals("dispatchTouchEvent") || pt.length != 1 || pt[0] != MotionEvent.class) continue;
                XposedBridge.hookMethod(m, new XC_MethodHook() {
                    @Override protected void beforeHookedMethod(MethodHookParam p) {
                        MotionEvent e = (MotionEvent) p.args[0];
                        if (e == null) return;
                        int a = e.getActionMasked();
                        if (a != MotionEvent.ACTION_DOWN && a != MotionEvent.ACTION_UP) return;
                        try { where.touch(Math.max(displayOf(e), displayOf(p.thisObject)), SystemClock.uptimeMillis()); }
                        catch (Throwable t) { error("display del tocco sulla tendina non letto", t); }
                    }
                });
                return 1;
            }
            XLog.i("[notif] " + cn + " senza dispatchTouchEvent");
        }
        return 0;
    }

    private static int hookStarter(ClassLoader cl) {
        Class<?> c = XposedHelpers.findClassIfExists(STARTER, cl);
        if (c == null) { XLog.i("[notif] StatusBarNotificationActivityStarter non trovata"); return 0; }
        int n = XposedBridge.hookAllMethods(c, "startNotificationIntent", new XC_MethodHook() {
            @Override protected void beforeHookedMethod(MethodHookParam p) {
                rowDisplay.remove();
                for (Object a : p.args) if (a instanceof View) { rowDisplay.set(displayOf(a)); return; }
            }
            @Override protected void afterHookedMethod(MethodHookParam p) { rowDisplay.remove(); }
        }).size();
        XposedBridge.hookAllMethods(c, "launchFullScreenIntent", new XC_MethodHook() {
            @Override protected void beforeHookedMethod(MethodHookParam p) { fullScreen.set(Boolean.TRUE); }
            @Override protected void afterHookedMethod(MethodHookParam p) { fullScreen.remove(); }
        });
        return n;
    }

    private static int hookSend() {
        int n = 0;
        for (Method m : PendingIntent.class.getDeclaredMethods()) {
            if (!m.getName().equals("sendAndReturnResult")) continue;
            Class<?>[] pt = m.getParameterTypes();
            int i = pt.length - 1;
            while (i >= 0 && pt[i] != Bundle.class) i--;
            if (i < 0) continue;
            final int options = i;
            XposedBridge.hookMethod(m, new XC_MethodHook() {
                @Override protected void beforeHookedMethod(MethodHookParam p) {
                    try { redirect((PendingIntent) p.thisObject, p.args, options); }
                    catch (Throwable t) { error("display di avvio non corretto", t); }
                }
            });
            n++;
        }
        return n;
    }

    private static void redirect(PendingIntent pi, Object[] args, int options) {
        if (!ModuleState.enabled() || fullScreen.get() != null) return;
        // un PendingIntent che non apre un'Activity non deve consumare il tocco
        if (!pi.isActivity()) return;
        Integer row = rowDisplay.get();
        int d = where.take(row != null ? row : NotificationDisplay.UNKNOWN, SystemClock.uptimeMillis());
        if (d <= 0) return;
        Bundle old = (Bundle) args[options];
        int asked = old != null ? old.getInt(KEY_DISPLAY, -1) : -1;
        if (asked > 0) return;   // chi ha chiesto un display esterno lo ottiene
        if (!exists(d)) { log("il display " + d + " non c'e' piu': app lasciata al telefono"); return; }
        Bundle b = old != null ? new Bundle(old) : new Bundle();
        b.putInt(KEY_DISPLAY, d);
        args[options] = b;
        log(pi.getCreatorPackage() + ": aperta sul display " + d + " (chiesto " + asked
                + ", riga " + (row != null ? row : "?") + ")");
    }

    /** Display di una view o di un evento, UNKNOWN se non si legge. */
    private static int displayOf(Object o) {
        try {
            if (o instanceof View) {
                Display d = ((View) o).getDisplay();
                return d != null ? d.getDisplayId() : NotificationDisplay.UNKNOWN;
            }
            return (Integer) XposedHelpers.callMethod(o, "getDisplayId");   // MotionEvent: API nascosta
        } catch (Throwable t) { return NotificationDisplay.UNKNOWN; }
    }

    private static boolean exists(int display) {
        Context c = (Context) XposedHelpers.callStaticMethod(
                XposedHelpers.findClass("android.app.ActivityThread", null), "currentApplication");
        return c == null || c.getSystemService(DisplayManager.class).getDisplay(display) != null;
    }

    private static void log(String s) { if (logged++ < 20) XLog.i("[notif] " + s); }

    private static void error(String s, Throwable t) { if (errors++ < 5) XLog.e("[notif] " + s, t); }

    private NotificationLaunch() {}
}
