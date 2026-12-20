/*
 * HyperDesktop Unlock
 * Copyright (c) 2026 Maurizio Laschi (the-marox)
 * SPDX-License-Identifier: MIT
 */
package io.maurizio.hyperdesktop;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.job.JobInfo;
import android.app.job.JobScheduler;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;

/**
 * Controllo aggiornamenti dalle release GitHub. Solo nel processo dell'app
 * (SettingsActivity e UpdateJobService), MAI dentro un hook: fa rete.
 *
 * Le impostazioni di questa funzione e l'ultimo esito stanno in un file di
 * preferenze privato dell'app (non quello letto dagli hook): cosi' funziona
 * anche se il modulo non e' attivo in LSPosed.
 */
final class UpdateChecker {

    static final String RELEASES_PAGE = "https://github.com/the-marox/HyperDesktopUnlock/releases";
    private static final String RELEASES_API =
        "https://api.github.com/repos/the-marox/HyperDesktopUnlock/releases?per_page=30";

    static final String FILE = "updates";
    static final String K_NOTIFY       = "update_notify";        // notifica in background
    static final String K_PRERELEASE   = "update_prerelease";    // considera anche le build di test
    static final boolean D_NOTIFY      = false;
    static final boolean D_PRERELEASE  = false;
    private static final String K_LAST_TAG     = "last_tag";
    private static final String K_LAST_URL     = "last_url";
    private static final String K_LAST_APK     = "last_apk";
    private static final String K_LAST_CHECK   = "last_check";   // ms, ultimo controllo riuscito
    private static final String K_NOTIFIED_TAG = "notified_tag";

    private static final int JOB_ID = 0x48445550;   // "HDUP"
    private static final long JOB_PERIOD_MS = 12L * 60 * 60 * 1000;
    private static final String CHANNEL = "updates";
    private static final int NOTIF_ID = 1;

    /** Una release trovata su GitHub. */
    static final class Release {
        final String tag, pageUrl, apkUrl;
        Release(String tag, String pageUrl, String apkUrl) {
            this.tag = tag; this.pageUrl = pageUrl; this.apkUrl = apkUrl;
        }
        boolean newerThanInstalled() { return AppVersion.isNewer(tag, installed()); }
    }

    private UpdateChecker() {}

    /** Versione installata: "1.15.0-test1" per le build di test della CI, "1.15.0" altrimenti. */
    static String installed() {
        String t = BuildConfig.RELEASE_TAG;
        if (t == null || t.isEmpty()) return BuildConfig.VERSION_NAME;
        return t.startsWith("v") ? t.substring(1) : t;
    }

    /** Si considerano le pre-release se l'utente lo chiede o se e' installata una build di test. */
    static boolean includePreReleases(Context ctx) {
        return prefs(ctx).getBoolean(K_PRERELEASE, D_PRERELEASE) || AppVersion.isPreRelease(installed());
    }

    static SharedPreferences prefs(Context c) {
        return c.getSharedPreferences(FILE, Context.MODE_PRIVATE);
    }

    /**
     * Chiede a GitHub la release piu' recente (bloccante: da un thread di sfondo).
     * Salva l'esito. @return null se la rete o GitHub non rispondono.
     */
    static Release fetch(Context ctx) {
        SharedPreferences p = prefs(ctx);
        boolean pre = includePreReleases(ctx);
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL(RELEASES_API).openConnection();
            c.setConnectTimeout(8000);
            c.setReadTimeout(8000);
            c.setRequestProperty("Accept", "application/vnd.github+json");
            c.setRequestProperty("User-Agent", "HyperDesktopUnlock/" + BuildConfig.VERSION_NAME);
            if (c.getResponseCode() != 200) return null;
            StringBuilder sb = new StringBuilder();
            try (BufferedReader r = new BufferedReader(new InputStreamReader(c.getInputStream(), "UTF-8"))) {
                String line;
                while ((line = r.readLine()) != null) sb.append(line);
            }
            JSONArray arr = new JSONArray(sb.toString());
            Release best = null;
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o == null || o.optBoolean("draft")) continue;
                String tag = o.optString("tag_name", "");
                if (tag.isEmpty()) continue;
                if (!pre && (o.optBoolean("prerelease") || AppVersion.isPreRelease(tag))) continue;
                if (best != null && !AppVersion.isNewer(tag, best.tag)) continue;
                String page = o.optString("html_url", RELEASES_PAGE);
                String apk = null;
                JSONArray assets = o.optJSONArray("assets");
                if (assets != null) {
                    for (int j = 0; j < assets.length(); j++) {
                        JSONObject a = assets.optJSONObject(j);
                        if (a != null && a.optString("name", "").endsWith(".apk")) {
                            apk = a.optString("browser_download_url", null);
                            break;
                        }
                    }
                }
                best = new Release(tag, page, apk);
            }
            if (best == null) return null;
            p.edit().putString(K_LAST_TAG, best.tag)
                    .putString(K_LAST_URL, best.pageUrl)
                    .putString(K_LAST_APK, best.apkUrl)
                    .putLong(K_LAST_CHECK, System.currentTimeMillis())
                    .apply();
            return best;
        } catch (Throwable t) {
            return null;
        } finally {
            if (c != null) c.disconnect();
        }
    }

    /** Ultimo esito salvato (per mostrarlo subito, prima della risposta di GitHub). */
    static Release cached(Context ctx) {
        SharedPreferences p = prefs(ctx);
        String tag = p.getString(K_LAST_TAG, null);
        if (tag == null) return null;
        return new Release(tag, p.getString(K_LAST_URL, RELEASES_PAGE), p.getString(K_LAST_APK, null));
    }

    static long lastCheck(Context ctx) { return prefs(ctx).getLong(K_LAST_CHECK, 0); }

    static void open(Context ctx, String url) {
        try {
            ctx.startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url == null ? RELEASES_PAGE : url))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        } catch (Throwable ignored) {}
    }

    // ------------------------------------------------------------------
    // controllo periodico in background (JobScheduler, nessuna dipendenza)
    // ------------------------------------------------------------------
    /** Attiva o toglie il job secondo l'opzione "notifica". Da chiamare all'apertura e al cambio. */
    static void schedule(Context ctx) {
        try {
            JobScheduler js = ctx.getSystemService(JobScheduler.class);
            if (js == null) return;
            if (!prefs(ctx).getBoolean(K_NOTIFY, D_NOTIFY)) { js.cancel(JOB_ID); return; }
            if (js.getPendingJob(JOB_ID) != null) return;
            JobInfo job = new JobInfo.Builder(JOB_ID, new ComponentName(ctx, UpdateJobService.class))
                    .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                    .setPeriodic(JOB_PERIOD_MS)
                    .setPersisted(true)
                    .build();
            js.schedule(job);
        } catch (Throwable ignored) {}
    }

    /** Dal job: notifica una release nuova, una volta sola per tag. */
    static void notifyIfNew(Context ctx, Release r) {
        if (r == null || !r.newerThanInstalled()) return;
        SharedPreferences p = prefs(ctx);
        if (!p.getBoolean(K_NOTIFY, D_NOTIFY)) return;
        if (r.tag.equals(p.getString(K_NOTIFIED_TAG, null))) return;
        try {
            if (Build.VERSION.SDK_INT >= 33 && ctx.checkSelfPermission(
                    android.Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return;
            NotificationManager nm = ctx.getSystemService(NotificationManager.class);
            if (nm == null) return;
            nm.createNotificationChannel(new NotificationChannel(CHANNEL,
                    ctx.getString(R.string.updates_channel), NotificationManager.IMPORTANCE_DEFAULT));
            // tocco: apre l'app, che mostra l'aggiornamento in alto con i pulsanti
            Intent open = new Intent(ctx, SettingsActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            PendingIntent pi = PendingIntent.getActivity(ctx, 0, open,
                    PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
            Notification n = new Notification.Builder(ctx, CHANNEL)
                    .setSmallIcon(R.drawable.ic_tile_monitor)
                    .setContentTitle(ctx.getString(R.string.updates_notif_title, r.tag))
                    .setContentText(ctx.getString(R.string.updates_notif_text, installed()))
                    .setContentIntent(pi)
                    .setAutoCancel(true)
                    .build();
            nm.notify(NOTIF_ID, n);
            p.edit().putString(K_NOTIFIED_TAG, r.tag).apply();
        } catch (Throwable ignored) {}
    }
}
