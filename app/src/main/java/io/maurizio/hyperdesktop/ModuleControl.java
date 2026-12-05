/*
 * HyperDesktop Unlock
 * Copyright (c) 2026 Maurizio Laschi (the-marox)
 * SPDX-License-Identifier: MIT
 */
package io.maurizio.hyperdesktop;

import android.app.Application;
import android.app.Instrumentation;
import android.content.BroadcastReceiver;
import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.Handler;
import android.os.HandlerThread;
import android.provider.Settings;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage.LoadPackageParam;

/**
 * Comandi dall'app del modulo (riquadri delle impostazioni rapide, schermata
 * Diagnostica) verso system_server e SystemUI.
 *
 * L'app manda un broadcast ORDINATO con Prefs.ACTION_COMMAND e l'extra "cmd". Solo
 * chi ha il permesso con firma del modulo puo' mandarlo (i ricevitori lo esigono),
 * e il risultato torna solo a chi l'ha mandato. Ogni processo agganciato aggiunge
 * la sua parte al risultato:
 *
 *   status            -> stato: versione caricata, monitor, mirroring, telefono,
 *                        "mostra tastiera virtuale con la tastiera fisica" (show_ime)
 *   (extra diag=true) -> in piu' la riga [diag] e le ultime righe di log del processo
 *   report            -> come status con diag=true, piu' la disposizione del monitor
 *                        (MonitorLayout): solo quando l'utente crea il report
 *   mirror / desktop  -> monitor in mirroring / di nuovo in desktop (riquadro "Monitor")
 *   enable / disable  -> interruttore generale (ModuleState) appena cambiato nell'app:
 *                        spento = monitor in mirroring, telefono normale, dock e
 *                        "tieni acceso" rilasciati, e gli hook non intervengono piu'
 *   (ogni risposta)   -> anche enabled=1/0
 *   touchpad_on/_off  -> telefono come touchpad adesso / telefono normale (riquadro "Touchpad")
 *   show_ime_off      -> spegne "mostra tastiera virtuale" (avviso nelle impostazioni):
 *                        acceso, blocca le lettere della tastiera fisica nelle app sul monitor
 *
 * In system_server il ricevitore si registra a fine avvio (sys.boot_completed);
 * in SystemUI quando parte l'Application.
 */
final class ModuleControl {

    private static final int BOOT_POLL_MS = 10_000;
    /** Settings.Secure.SHOW_IME_WITH_HARD_KEYBOARD (@hide). */
    static final String KEY_SHOW_IME = "show_ime_with_hard_keyboard";
    /** Cadenza dei tentativi di registrazione a fine avvio (10 s, poi 60 s). */
    private static final BootRegistrationRetry RETRY = new BootRegistrationRetry();
    private static Handler handler;
    private static boolean registered;

    // ------------------------------------------------------------------
    // system_server
    // ------------------------------------------------------------------
    static void startSystemServer() {
        handler().postDelayed(REGISTER, 15_000);
    }

    private static final Runnable REGISTER = new Runnable() {
        @Override public void run() {
            if (registered) return;
            Context ctx = bootCompleted() ? systemContext() : null;
            if (ctx != null) {
                try {
                    IntentFilter f = new IntentFilter(Prefs.ACTION_COMMAND);
                    f.setPriority(100);   // prima di SystemUI nel broadcast ordinato
                    ctx.registerReceiver(SYSTEM_RECEIVER, f, Prefs.PERMISSION_APPLY, handler(),
                            Context.RECEIVER_EXPORTED);
                    registered = true;
                    XLog.i("[control] pronto per i comandi dell'app");
                } catch (Throwable t) { XLog.e("[control] registrazione fallita", t); }
            }
            // 0 = registrato: si smette; altrimenti 10 s, poi 60 s per sempre
            long delay = RETRY.afterAttempt(registered);
            if (delay == 0) return;
            if (RETRY.enteringSlowMode()) {
                XLog.i("[control] in attesa di sys.boot_completed: nuovi tentativi ogni "
                        + (delay / 1000) + " s");
            }
            handler().postDelayed(this, delay);
        }
    };

    private static final BroadcastReceiver SYSTEM_RECEIVER = new BroadcastReceiver() {
        @Override public void onReceive(Context c, Intent i) {
            String cmd = "status";
            boolean imeOff = false;
            try {
                String c0 = i.getStringExtra(Prefs.EXTRA_CMD);
                if (c0 != null) cmd = c0;
                Prefs.refresh();
                boolean on = ModuleState.refresh();
                switch (cmd) {
                    case "enable":       break;   // gia' riletto: vale dal prossimo uso degli hook
                    case "disable":      if (!on) disable(c); break;
                    case "mirror":       setMirror(c, true);  break;
                    case "desktop":
                        if (on) setMirror(c, false);
                        else XLog.i("[control] desktop ignorato: modulo spento dall'interruttore");
                        break;
                    case "touchpad_on":  if (on) PhoneScreen.touchpadNow(true);  break;
                    case "touchpad_off": PhoneScreen.touchpadNow(false); break;
                    case "show_ime_off": imeOff = showImeOff(c); break;
                    default: break;
                }
                if (isOrderedBroadcast()) {
                    int monitor = ExternalDisplayGate.present ? ExternalDisplayGate.externalId : -1;
                    StringBuilder sb = new StringBuilder();
                    sb.append("version=").append(BuildConfig.VERSION_NAME).append('\n');
                    sb.append("enabled=").append(on ? 1 : 0).append('\n');
                    sb.append("monitor=").append(monitor).append('\n');
                    sb.append("mirror=").append(mirrorSetting(c)).append('\n');
                    sb.append("phone=").append(PhoneScreen.state()).append('\n');
                    sb.append("touchpad=").append(Touchpad.active).append('\n');
                    sb.append(MonitorDimmer.describe()).append('\n');
                    // appena scritto da qui: niente rilettura (una cache vecchia darebbe un falso "fallito")
                    sb.append("show_ime=").append(imeOff ? 0 : secureInt(c, KEY_SHOW_IME)).append('\n');
                    if (i.getBooleanExtra(Prefs.EXTRA_DIAG, false)) {
                        sb.append("\n=== system_server ===\n").append(Diag.last).append("\n\n");
                        if ("report".equals(cmd)) {
                            sb.append("--- monitor ---\n").append(MonitorLayout.describe(monitor)).append('\n');
                        }
                        sb.append(XLog.recent());
                    }
                    setResultData(concat(getResultData(), sb.toString()));
                }
            } catch (Throwable t) { XLog.e("[control] comando " + cmd + " fallito", t); }
        }
    };

    /**
     * Riquadro "Monitor": scrive la stessa impostazione che usa la finestra di
     * collegamento (Secure.mirror_built_in_display). La guardia del mirroring
     * blocca le scritture di "1" da system_server: questa e' voluta dall'utente,
     * quindi passa (solo questo thread, solo per questa scrittura).
     */
    private static void setMirror(Context c, boolean mirror) {
        int cur = mirrorSetting(c);
        if (mirror && !ExternalDisplayGate.present) { XLog.i("[control] mirroring ignorato: nessun monitor in desktop"); return; }
        if (cur == (mirror ? 1 : 0)) return;   // gia' cosi'
        ContentResolver cr = c.getContentResolver();
        SettingsGuardHooks.USER_WRITE.set(Boolean.TRUE);
        try { Settings.Secure.putInt(cr, SettingsGuardHooks.KEY_MIRROR, mirror ? 1 : 0); }
        finally { SettingsGuardHooks.USER_WRITE.remove(); }
        XLog.i("[control] monitor -> " + (mirror ? "MIRRORING" : "DESKTOP") + " (riquadro)");
        if (mirror) {
            PhoneScreen.onMirroring();             // il monitor ripete il telefono: deve essere acceso
            DockAccessibility.onExternalRemoved(); // e il dock non deve comparire sul telefono
        } else {
            resumeDesktop(c, 0);
        }
    }

    /**
     * Interruttore generale spento: si torna al comportamento originale di HyperOS.
     * Con il monitor in desktop si passa al mirroring (setMirror rimette anche il
     * telefono e toglie il dock); senza monitor resta solo da rilasciare "tieni acceso".
     * Densita'/risoluzione gia' applicate restano fino allo scollegamento del monitor.
     */
    private static void disable(Context c) {
        XLog.i("[control] modulo SPENTO dall'interruttore");
        if (ExternalDisplayGate.present) setMirror(c, true);   // + telefono normale, dock tolto
        PhoneScreen.onMirroring();          // telefono normale anche se era gia' in mirroring
        DesktopSession.onExternalRemoved(); // rilascia "tieni acceso"
    }

    /** Di ritorno al desktop: dock e sessione come dopo la scelta "Computer". */
    private static void resumeDesktop(final Context c, final int tries) {
        handler().postDelayed(new Runnable() {
            @Override public void run() {
                if (!ExternalDisplayGate.present) {
                    if (tries < 16) resumeDesktop(c, tries + 1);
                    else XLog.i("[control] nessun monitor in desktop dopo il cambio");
                    return;
                }
                DockAccessibility.onExternalAdded();
                PhoneScreen.onDesktopResumed();
                if (!Prefs.autoLaunch()) return;
                // come dopo la scelta "Computer": il desktop si apre quando il servizio
                // del dock e' collegato (vedi LauncherHooks)
                LauncherHooks.launchWhenReady(c, handler(), true, 0, "riquadro Monitor");
            }
        }, tries == 0 ? 1500 : 500);
    }

    private static int mirrorSetting(Context c) {
        return secureInt(c, SettingsGuardHooks.KEY_MIRROR);
    }

    /** -1 = assente o non leggibile. */
    private static int secureInt(Context c, String key) {
        try { return Settings.Secure.getInt(c.getContentResolver(), key, -1); }
        catch (Throwable t) { return -1; }
    }

    /**
     * "Mostra tastiera virtuale" acceso con la tastiera fisica: la tastiera del
     * sistema tiene aperta una sessione a schermo per l'app sul monitor e le
     * lettere vi restano bloccate finche' non si blocca e sblocca il telefono.
     * Si spegne solo su richiesta dell'utente (pulsante dell'avviso nell'app).
     * @return true se ora e' spento
     */
    private static boolean showImeOff(Context c) {
        if (secureInt(c, KEY_SHOW_IME) == 0) return true;
        try {
            if (!Settings.Secure.putInt(c.getContentResolver(), KEY_SHOW_IME, 0)) return false;
            XLog.i("[control] 'mostra tastiera virtuale' spento dall'app");
            return true;
        } catch (Throwable t) {
            XLog.e("[control] spegnimento di 'mostra tastiera virtuale' fallito", t);
            return false;
        }
    }

    // ------------------------------------------------------------------
    // SystemUI: solo la sua parte del report
    // ------------------------------------------------------------------
    static void hookSystemUi(LoadPackageParam lp) {
        XposedHelpers.findAndHookMethod(Instrumentation.class, "callApplicationOnCreate",
                Application.class, new XC_MethodHook() {
            @Override protected void afterHookedMethod(MethodHookParam p) {
                if (registered) return;
                try {
                    Context ctx = (Context) p.args[0];
                    ctx.registerReceiver(SYSTEMUI_RECEIVER, new IntentFilter(Prefs.ACTION_COMMAND),
                            Prefs.PERMISSION_APPLY, null, Context.RECEIVER_EXPORTED);
                    registered = true;
                } catch (Throwable t) { XLog.e("[control] registrazione in SystemUI fallita", t); }
            }
        });
    }

    private static final BroadcastReceiver SYSTEMUI_RECEIVER = new BroadcastReceiver() {
        @Override public void onReceive(Context c, Intent i) {
            try {
                if (!isOrderedBroadcast() || !i.getBooleanExtra(Prefs.EXTRA_DIAG, false)) return;
                setResultData(concat(getResultData(),
                        "\n=== systemui ===\n" + Diag.last + "\n\n" + XLog.recent()));
            } catch (Throwable t) { XLog.e("[control] report di SystemUI fallito", t); }
        }
    };

    // ------------------------------------------------------------------
    private static String concat(String a, String b) { return a == null ? b : a + b; }

    private static boolean bootCompleted() {
        try {
            Object v = XposedHelpers.callStaticMethod(
                XposedHelpers.findClass("android.os.SystemProperties", null), "get", "sys.boot_completed");
            return "1".equals(v);
        } catch (Throwable t) { return false; }
    }

    private static Context systemContext() {
        try {
            Object at = XposedHelpers.callStaticMethod(
                XposedHelpers.findClass("android.app.ActivityThread", null), "currentActivityThread");
            return (Context) XposedHelpers.callMethod(at, "getSystemContext");
        } catch (Throwable t) { return null; }
    }

    private static synchronized Handler handler() {
        if (handler == null) {
            HandlerThread t = new HandlerThread("HyperDesktop-control");
            // in system_server un'eccezione non gestita ucciderebbe il processo
            t.setUncaughtExceptionHandler(new Thread.UncaughtExceptionHandler() {
                @Override public void uncaughtException(Thread th, Throwable e) {
                    try { XLog.e("[control] eccezione non gestita sul thread", e); } catch (Throwable ignored) {}
                    try {   // il ricevitore usava il Looper morto: lo si toglie e si registra di nuovo
                        Context c = systemContext();
                        if (registered && c != null) c.unregisterReceiver(SYSTEM_RECEIVER);
                    } catch (Throwable ignored) {}
                    registered = false;
                    RETRY.reset();
                    synchronized (ModuleControl.class) { handler = null; }
                    try { handler().postDelayed(REGISTER, BOOT_POLL_MS); } catch (Throwable ignored) {}
                }
            });
            t.start();
            handler = new Handler(t.getLooper());
        }
        return handler;
    }

    private ModuleControl() {}
}
