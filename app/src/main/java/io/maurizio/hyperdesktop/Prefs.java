/*
 * HyperDesktop Unlock
 * Copyright (c) 2026 Maurizio Laschi (the-marox)
 * SPDX-License-Identifier: MIT
 */
package io.maurizio.hyperdesktop;

import android.os.SystemClock;

import java.io.File;

import de.robv.android.xposed.XSharedPreferences;

/**
 * Impostazioni lette DAGLI HOOK (system_server, SystemUI).
 *
 * Le scrive l'app del modulo (SettingsActivity) con MODE_WORLD_READABLE; LSPosed
 * (meta-data xposedsharedprefs) le rende leggibili ai processi agganciati.
 * Ogni opzione e' letta al momento dell'uso e il file viene ricontrollato al
 * massimo una volta al secondo, quindi le modifiche valgono senza riavvio e la
 * lettura costa pochissimo anche sul thread dell'input.
 *
 * Le costanti qui sotto sono condivise con SettingsActivity: sono tutte costanti
 * di compilazione, quindi l'app non carica questa classe (ne' l'API Xposed).
 */
final class Prefs {

    /** Pacchetto dell'app del modulo (dalla 1.12.8 io.github.the_marox.hyperdesktop). */
    static final String PKG  = BuildConfig.APPLICATION_ID;
    /** Pacchetto usato fino alla 1.12.7: se e' ancora installato l'app avvisa di disinstallarlo. */
    static final String OLD_PKG = "io.maurizio.hyperdesktop";
    static final String FILE = "settings";

    /** Broadcast con cui l'app chiede a system_server di riapplicare subito le impostazioni. */
    static final String ACTION_APPLY     = PKG + ".APPLY_SETTINGS";
    static final String PERMISSION_APPLY = PKG + ".permission.APPLY_SETTINGS";
    /** Comandi e stato (broadcast ordinato) tra l'app e i processi agganciati: vedi ModuleControl. */
    static final String ACTION_COMMAND   = PKG + ".COMMAND";
    static final String EXTRA_CMD        = "cmd";
    static final String EXTRA_DIAG       = "diag";
    /** system_server -> SystemUI: metti una finestra libera a un rettangolo (FreeformWindowsUi). */
    static final String ACTION_WINDOW    = PKG + ".WINDOW";

    /** Interruttore generale (ModuleState): spento = gli hook non intervengono. */
    static final String K_ENABLED        = "module_enabled";
    static final String K_LAUNCHER_PKG   = "launcher_pkg";
    static final String K_BLOCK_STOCK_HOME = "block_stock_home";
    static final String K_AUTO_LAUNCH    = "auto_launch";
    static final String K_EXTRA_APPS     = "extra_apps";
    static final String K_MANAGE_A11Y    = "manage_accessibility";
    static final String K_PHONE_OFF      = "phone_screen_off";
    static final String K_SHORTCUTS      = "shortcuts";
    static final String K_SWITCHER       = "switcher_preview";
    static final String K_TOUCHPAD       = "touchpad";
    static final String K_TOUCHPAD_SENS  = "touchpad_sensitivity";   // "1".."20", assente = SENS_DEFAULT
    static final String K_PHONE_KEYBOARD = "phone_keyboard";
    static final String K_TOUCHPAD_BACK  = "touchpad_back";
    static final String K_DENSITY        = "monitor_density";
    static final String K_SCALE          = "monitor_scale";   // "1.25" ecc.; assente = usa K_DENSITY
    static final String K_RESOLUTION     = "monitor_resolution";
    static final String K_REFRESH        = "monitor_refresh";   // opzione tolta nella 1.16.0: letta solo per ripulire
    static final String K_MODES_CACHE    = "modes_cache";   // solo l'app: modalita' viste sull'ultimo monitor
    static final String K_KEEP_AWAKE     = "keep_awake";
    static final String K_FIT_STATUS_BAR = "monitor_fit_status_bar";
    static final String K_FREEFORM_LAUNCH = "monitor_freeform_launch";
    static final String K_MONITOR_CAPTION = "monitor_window_caption";
    static final String K_AUTO_DIM       = "monitor_auto_dim";
    static final String K_DIM_MAX        = "monitor_dim_max";   // "10".."90" (%), assente = DIM_DEFAULT
    static final String K_MONITOR_NITS   = "monitor_max_nits";  // vuoto = sconosciuta (curva relativa)

    static final boolean D_ENABLED       = true;
    static final String  D_LAUNCHER_PKG  = "cu.axel.smartdock";
    static final boolean D_BLOCK_STOCK_HOME = false;
    static final boolean D_AUTO_LAUNCH   = true;
    static final boolean D_MANAGE_A11Y   = true;
    static final boolean D_PHONE_OFF     = true;
    static final boolean D_SHORTCUTS     = true;
    static final boolean D_SWITCHER      = true;
    static final boolean D_TOUCHPAD      = false;
    static final boolean D_PHONE_KEYBOARD = true;
    static final boolean D_TOUCHPAD_BACK = true;
    static final boolean D_KEEP_AWAKE    = false;
    static final boolean D_FIT_STATUS_BAR = false;   // sperimentale: spento finche' non e' provato
    static final boolean D_AUTO_DIM      = false;
    static final boolean D_FREEFORM_LAUNCH = false;   // sperimentale
    static final boolean D_MONITOR_CAPTION = false;   // sperimentale (SystemUI)

    /**
     * Densita': chiave assente = non toccare; 0 = predefinita del monitor;
     * altrimenti valori tra MIN e MAX. Un valore illeggibile vale INVALID (ignorato).
     */
    static final int DENSITY_DEFAULT = 0;
    static final int DENSITY_INVALID = -1;
    static final int DENSITY_MIN     = 100;
    static final int DENSITY_MAX     = 800;

    private static final long RECHECK_MS = 1000;
    private static final long RETRY_MS   = 30_000;   // se l'apertura fallisce, niente tentativi a ogni tasto

    private static XSharedPreferences xp;
    private static long lastCheck;
    private static long failedAt;

    /** @return null se le impostazioni non sono disponibili (si usano i predefiniti). */
    private static synchronized XSharedPreferences p() {
        long now = SystemClock.uptimeMillis();
        if (xp == null) {
            if (failedAt != 0 && now - failedAt < RETRY_MS) return null;
            try {
                xp = new XSharedPreferences(PKG, FILE);
                lastCheck = now;
            } catch (Throwable t) {
                failedAt = now;
                XLog.e("[prefs] apertura impostazioni fallita, uso i predefiniti", t);
                return null;
            }
        } else if (now - lastCheck >= RECHECK_MS) {
            lastCheck = now;
            try { xp.reload(); } catch (Throwable ignored) {}   // rilegge solo se il file e' cambiato
        }
        return xp;
    }

    /** Prima apertura all'avvio del processo, fuori dai percorsi critici (input). */
    static void warmUp() { p(); }

    /** Rilettura immediata (dopo il broadcast di SettingsActivity). */
    static synchronized void refresh() {
        if (xp == null) { p(); return; }
        lastCheck = SystemClock.uptimeMillis();
        try { xp.reload(); } catch (Throwable ignored) {}
    }

    static boolean has(String k) {
        try { XSharedPreferences x = p(); return x != null && x.contains(k); }
        catch (Throwable t) { return false; }
    }

    static boolean bool(String k, boolean def) {
        try { XSharedPreferences x = p(); return x != null ? x.getBoolean(k, def) : def; }
        catch (Throwable t) { return def; }
    }

    static String str(String k, String def) {
        try {
            XSharedPreferences x = p();
            String v = x != null ? x.getString(k, def) : def;
            return (v == null || v.trim().isEmpty()) ? def : v.trim();
        } catch (Throwable t) { return def; }
    }

    static int integer(String k, int def) {
        try { return Integer.parseInt(str(k, String.valueOf(def))); } catch (Throwable t) { return def; }
    }

    static String  launcherPkg()   { return str(K_LAUNCHER_PKG, D_LAUNCHER_PKG); }
    static boolean autoLaunch()    { return bool(K_AUTO_LAUNCH, D_AUTO_LAUNCH); }
    static boolean blockStockHome() { return bool(K_BLOCK_STOCK_HOME, D_BLOCK_STOCK_HOME); }
    static String  extraApps()     { return str(K_EXTRA_APPS, ""); }
    static String  resolution()    { return str(K_RESOLUTION, ""); }
    static String  refreshRate()   { return str(K_REFRESH, ""); }
    static boolean manageA11y()    { return bool(K_MANAGE_A11Y, D_MANAGE_A11Y); }
    static boolean phoneOff()      { return bool(K_PHONE_OFF, D_PHONE_OFF); }
    static boolean shortcuts()     { return bool(K_SHORTCUTS, D_SHORTCUTS); }
    static boolean switcherPreview() { return bool(K_SWITCHER, D_SWITCHER); }
    static boolean keepAwake()     { return bool(K_KEEP_AWAKE, D_KEEP_AWAKE); }
    static boolean fitStatusBar()  { return bool(K_FIT_STATUS_BAR, D_FIT_STATUS_BAR); }
    static boolean touchpad()      { return bool(K_TOUCHPAD, D_TOUCHPAD); }
    static boolean phoneKeyboard() { return bool(K_PHONE_KEYBOARD, D_PHONE_KEYBOARD); }
    static boolean touchpadBack()  { return bool(K_TOUCHPAD_BACK, D_TOUCHPAD_BACK); }
    static final int SENS_MIN = 1, SENS_MAX = 20, SENS_DEFAULT = 6;
    static int     touchpadSensitivity() {
        int v = integer(K_TOUCHPAD_SENS, SENS_DEFAULT);
        return Math.max(SENS_MIN, Math.min(SENS_MAX, v));
    }
    static int     density()       { return integer(K_DENSITY, DENSITY_INVALID); }
    /** Densita' dal fattore di scala; -1 se non impostato o non valido. */
    static int     scaleDensity()  { return MonitorScale.dpiFor(str(K_SCALE, "")); }
    static boolean monitorCaption() { return bool(K_MONITOR_CAPTION, D_MONITOR_CAPTION); }
    static boolean freeformLaunch() { return bool(K_FREEFORM_LAUNCH, D_FREEFORM_LAUNCH); }
    static boolean autoDim()       { return bool(K_AUTO_DIM, D_AUTO_DIM); }
    static final int NITS_MIN = 100, NITS_MAX = 2000;
    /** Luminosita' massima dichiarata del monitor; 0 = non impostata o fuori intervallo. */
    static int     monitorNits() {
        int v = integer(K_MONITOR_NITS, 0);
        return (v >= NITS_MIN && v <= NITS_MAX) ? v : 0;
    }
    static final int DIM_MIN = 10, DIM_MAX = 90, DIM_DEFAULT = 50;
    static int     dimMax() {
        int v = integer(K_DIM_MAX, DIM_DEFAULT);
        return Math.max(DIM_MIN, Math.min(DIM_MAX, v));
    }

    /** Per la riga di diagnostica; null se questo processo non usa le impostazioni. */
    static synchronized String describeIfLoaded() {
        if (xp == null) return failedAt != 0 ? "settings: unavailable, using defaults" : null;
        try {
            File f = xp.getFile();
            if (f.canRead()) return "settings: saved";
            if (f.exists())  return "settings: NOT readable (" + f + ")";
            return "settings: defaults";
        } catch (Throwable t) { return "settings: unavailable (" + t.getClass().getSimpleName() + ")"; }
    }

    private Prefs() {}
}
