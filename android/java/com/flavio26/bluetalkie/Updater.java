package com.flavio26.bluetalkie;

import android.app.Activity;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageInstaller;
import android.content.pm.PackageManager;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.security.MessageDigest;

/**
 * Aviso de actualización: consulta la última versión publicada en GitHub (con Wi-Fi o datos),
 * descarga el APK, comprueba su huella SHA-256 y lo instala con PackageInstaller.
 * La radio no depende de esto: sin Internet simplemente no hace nada.
 */
final class Updater {
    interface Listener { void onUpdate(JSONObject info); }

    static final String API = "https://api.github.com/repos/flavio26/bluetalkie/releases/latest";
    static final String ACTION_STATUS = "com.flavio26.bluetalkie.INSTALL_STATUS";
    private static final long AUTO_EVERY = 3L * 3600 * 1000; // búsqueda automática como mucho cada 3 h

    private static Updater inst;
    static synchronized Updater get(Context c) {
        if (inst == null) inst = new Updater(c.getApplicationContext());
        return inst;
    }

    private final Context ctx;
    private final SharedPreferences prefs;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final File file, part;
    final String current;

    private volatile Listener listener;
    private volatile Activity host;
    // estados: idle, checking, none, offline, available, downloading, ready, permission, installing, error, done
    private String state = "idle", latest, apkUrl, sumsUrl, apkName, notes, error = "";
    private long size;
    private int progress;
    private boolean busy, netWatch;
    private volatile boolean foreground;
    private volatile Intent pendingConfirm;
    private long installingSince, lastTry;
    private static final long RETRY_EVERY = 15L * 60 * 1000; // si falla la consulta automática, no reintentar antes de 15 min

    private Updater(Context c) {
        ctx = c;
        prefs = c.getSharedPreferences("update", Context.MODE_PRIVATE);
        String v = "0";
        try { v = c.getPackageManager().getPackageInfo(c.getPackageName(), 0).versionName; } catch (Throwable ignored) {}
        current = v;
        latest = prefs.getString("latest", "");
        apkUrl = prefs.getString("apk", "");
        sumsUrl = prefs.getString("sums", "");
        apkName = prefs.getString("name", "");
        notes = prefs.getString("notes", "");
        size = prefs.getLong("size", 0);
        file = new File(c.getCacheDir(), "update.apk");
        part = new File(c.getCacheDir(), "update.part");
        if (hasNewer()) state = "available";
        else { file.delete(); part.delete(); }
    }

    private boolean hasNewer() { return Versions.newer(latest, current) && apkUrl != null && !apkUrl.isEmpty(); }

    // ---------------------------------------------------------------- interfaz
    void setListener(Listener l) { listener = l; if (l != null) emit(); }
    void attach(Activity a) { host = a; }
    void detach(Activity a) { if (host == a) host = null; }

    synchronized JSONObject info() {
        JSONObject o = new JSONObject();
        try {
            o.put("state", state).put("current", current).put("latest", latest).put("has", hasNewer())
             .put("progress", progress).put("size", size).put("notes", notes).put("error", error);
        } catch (JSONException ignored) {}
        return o;
    }

    private void emit() {
        final Listener l = listener;
        if (l == null) return;
        final JSONObject o = info();
        main.post(new Runnable() { public void run() { l.onUpdate(o); } });
    }

    private void set(String s, String err) {
        synchronized (this) { state = s; if (err != null) error = err; }
        emit();
    }

    // ---------------------------------------------------------------- red
    boolean online() {
        try {
            ConnectivityManager cm = (ConnectivityManager) ctx.getSystemService(Context.CONNECTIVITY_SERVICE);
            Network n = cm == null ? null : cm.getActiveNetwork();
            NetworkCapabilities c = n == null ? null : cm.getNetworkCapabilities(n);
            return c != null && c.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET);
        } catch (Throwable e) { return false; }
    }

    /** Cuando el móvil se conecta a una Wi-Fi o a datos con Internet, busca actualizaciones (si toca). */
    void watchNetwork() {
        if (netWatch) return;
        netWatch = true;
        try {
            ConnectivityManager cm = (ConnectivityManager) ctx.getSystemService(Context.CONNECTIVITY_SERVICE);
            cm.registerDefaultNetworkCallback(new ConnectivityManager.NetworkCallback() {
                private Network validated;
                @Override public void onCapabilitiesChanged(Network n, NetworkCapabilities c) {
                    boolean v = c.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED);
                    if (v && !n.equals(validated)) { // solo al pasar a "con Internet", no en cada cambio de cobertura
                        validated = n;
                        main.post(new Runnable() { public void run() { check(false); } });
                    } else if (!v && n.equals(validated)) validated = null;
                }
                @Override public void onLost(Network n) { if (n.equals(validated)) validated = null; }
            });
        } catch (Throwable ignored) {}
    }

    // ---------------------------------------------------------------- comprobar
    void check(final boolean manual) {
        boolean go;
        synchronized (this) {
            if (busy || "downloading".equals(state) || "installing".equals(state)) return;
            long now = System.currentTimeMillis();
            if (!manual && now - prefs.getLong("last", 0) < AUTO_EVERY) return;
            if (!manual && now - lastTry < RETRY_EVERY) return;
            if (!online()) {
                if (manual) { state = hasNewer() ? "available" : "offline"; error = "Sin conexión: conéctate a una Wi-Fi o activa los datos"; }
                else return;
                go = false;
            } else {
                busy = true; go = true; lastTry = System.currentTimeMillis();
                if (manual) { state = "checking"; error = ""; }
            }
        }
        emit();
        if (!go) return;
        new Thread(new Runnable() { public void run() {
            try {
                JSONObject r = new JSONObject(new String(fetch(API, true), "UTF-8"));
                String tag = r.optString("tag_name", "");
                String apk = "", name = "", sums = ""; long sz = 0;
                JSONArray as = r.optJSONArray("assets");
                for (int i = 0; as != null && i < as.length(); i++) {
                    JSONObject a = as.getJSONObject(i);
                    String n = a.optString("name", "");
                    if (n.toLowerCase().endsWith(".apk") && apk.isEmpty()) { apk = a.optString("browser_download_url", ""); name = n; sz = a.optLong("size", 0); }
                    else if (n.equalsIgnoreCase("SHA256SUMS.txt")) sums = a.optString("browser_download_url", "");
                }
                String body = r.optString("body", "");
                if (body.length() > 600) body = body.substring(0, 600) + "…";
                prefs.edit().putLong("last", System.currentTimeMillis()).putString("latest", tag).putString("apk", apk)
                        .putString("sums", sums).putString("name", name).putString("notes", body).putLong("size", sz).apply();
                synchronized (Updater.this) {
                    if (!tag.equals(latest)) { file.delete(); if ("ready".equals(state) || "permission".equals(state)) state = "available"; }
                    latest = tag; apkUrl = apk; sumsUrl = sums; apkName = name; notes = body; size = sz; error = "";
                    if (hasNewer()) { if (!"ready".equals(state) && !"permission".equals(state)) state = "available"; }
                    else state = manual ? "none" : "idle";
                }
            } catch (Throwable e) {
                synchronized (Updater.this) {
                    if (manual) { error = "No se pudo consultar las actualizaciones (" + short_(e) + ")"; state = hasNewer() ? "available" : "error"; }
                    else if ("checking".equals(state)) state = hasNewer() ? "available" : "idle";
                }
            } finally {
                synchronized (Updater.this) { busy = false; }
                emit();
            }
        } }, "bt-update-check").start();
    }

    // ---------------------------------------------------------------- descargar e instalar
    /** Botón "Actualizar": descarga si hace falta y lanza la instalación. */
    void start() {
        String s;
        synchronized (this) { s = state; }
        if ("installing".equals(s) && System.currentTimeMillis() - installingSince > 30000 && file.exists()) s = "ready"; // el instalador no respondió
        if ("downloading".equals(s) || "installing".equals(s) || "checking".equals(s)) return;
        if (("ready".equals(s) || "permission".equals(s)) && file.exists()) { install(); return; }
        if (!hasNewer()) { check(true); return; }
        if (!online()) { set("available", "Sin conexión: conéctate a una Wi-Fi o activa los datos"); return; }
        synchronized (this) { state = "downloading"; progress = 0; error = ""; }
        emit();
        final String url, sumUrl, name; final long expectSize;
        synchronized (this) { url = apkUrl; sumUrl = sumsUrl; name = apkName; expectSize = size; }
        new Thread(new Runnable() { public void run() {
            try {
                String expected = null;
                if (sumUrl != null && !sumUrl.isEmpty()) {
                    try { expected = Versions.sumFor(new String(fetch(sumUrl, false), "UTF-8"), name); } catch (Throwable ignored) {}
                    if (expected == null) throw new IOException("no se pudo comprobar la huella de la descarga");
                }
                HttpURLConnection c = open(url, false);
                MessageDigest md = MessageDigest.getInstance("SHA-256");
                long total = c.getContentLengthLong();
                if (total <= 0) total = expectSize;
                try {
                    InputStream in = c.getInputStream();
                    OutputStream out = new FileOutputStream(part);
                    try {
                        byte[] b = new byte[16384]; long got = 0; int n, last = -1;
                        while ((n = in.read(b)) > 0) {
                            out.write(b, 0, n); md.update(b, 0, n); got += n;
                            if (got > 200L * 1024 * 1024) throw new IOException("descarga demasiado grande");
                            if (total > 0) {
                                int p = (int) Math.min(99, got * 100 / total);
                                if (p != last) { last = p; synchronized (Updater.this) { progress = p; } emit(); }
                            }
                        }
                    } finally { try { out.close(); } catch (Throwable ignored) {} try { in.close(); } catch (Throwable ignored) {} }
                } finally { c.disconnect(); }
                String sha = Versions.hex(md.digest());
                if (expected != null && !expected.equalsIgnoreCase(sha)) throw new IOException("la descarga llegó dañada, vuelve a intentarlo");
                file.delete();
                if (!part.renameTo(file)) throw new IOException("no se pudo guardar la descarga");
                synchronized (Updater.this) { state = "ready"; progress = 100; }
                emit();
                main.post(new Runnable() { public void run() { install(); } });
            } catch (Throwable e) {
                part.delete();
                set("error", "Falló la descarga (" + short_(e) + ")");
                synchronized (Updater.this) { if (hasNewer()) state = "available"; }
                emit();
            }
        } }, "bt-update-download").start();
    }

    /** Lanza el instalador del sistema. La primera vez Android pide permitir "instalar apps desconocidas". */
    void install() {
        final Activity a = host;
        if (!file.exists()) { set(hasNewer() ? "available" : "idle", null); return; }
        if (a == null) { set("ready", null); return; } // seguirá al volver a abrir la app
        if (!ctx.getPackageManager().canRequestPackageInstalls()) {
            set("permission", "");
            try { a.startActivity(new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:" + ctx.getPackageName()))); }
            catch (Throwable e) { set("permission", "Abre Ajustes > Apps > BlueTalkie > Instalar apps desconocidas"); }
            return;
        }
        synchronized (this) { installingSince = System.currentTimeMillis(); }
        pendingConfirm = null;
        set("installing", "");
        new Thread(new Runnable() { public void run() {
            try {
                PackageInstaller pi = ctx.getPackageManager().getPackageInstaller();
                PackageInstaller.SessionParams p = new PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL);
                p.setAppPackageName(ctx.getPackageName());
                p.setSize(file.length());
                if (Build.VERSION.SDK_INT >= 31) p.setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED);
                int id = pi.createSession(p);
                PackageInstaller.Session s = null;
                try {
                    s = pi.openSession(id);
                    OutputStream out = s.openWrite("base.apk", 0, file.length());
                    InputStream in = new FileInputStream(file);
                    try {
                        byte[] b = new byte[65536]; int n;
                        while ((n = in.read(b)) > 0) out.write(b, 0, n);
                        s.fsync(out);
                    } finally { in.close(); out.close(); }
                    Intent i = new Intent(ACTION_STATUS).setClass(ctx, UpdateReceiver.class);
                    int fl = PendingIntent.FLAG_UPDATE_CURRENT | (Build.VERSION.SDK_INT >= 31 ? PendingIntent.FLAG_MUTABLE : 0);
                    s.commit(PendingIntent.getBroadcast(ctx, id, i, fl).getIntentSender());
                    s.close(); s = null;
                } catch (Throwable e) {
                    try { if (s != null) s.close(); } catch (Throwable ignored) {}
                    try { pi.abandonSession(id); } catch (Throwable ignored) {}
                    throw e;
                }
            } catch (Throwable e) {
                set("ready", "No se pudo iniciar la instalación (" + short_(e) + ")");
            }
        } }, "bt-update-install").start();
    }

    /** El sistema necesita que el usuario confirme: abre su pantalla desde la app visible si es posible. */
    void confirm(Intent confirm) {
        Activity a = host;
        if (a == null || !foreground) { pendingConfirm = confirm; return; } // se abrirá al volver a la app
        try { pendingConfirm = null; a.startActivity(confirm); }
        catch (Throwable e) { pendingConfirm = confirm; set("ready", "No se pudo abrir el instalador"); }
    }

    void paused() { foreground = false; }

    void installResult(int status, String msg) {
        if (status == PackageInstaller.STATUS_SUCCESS) { file.delete(); set("done", ""); return; }
        String err;
        if (status == PackageInstaller.STATUS_FAILURE_ABORTED) err = "Instalación cancelada";
        else if (status == PackageInstaller.STATUS_FAILURE_CONFLICT || status == PackageInstaller.STATUS_FAILURE_INCOMPATIBLE)
            err = "Android no acepta esta versión encima de la tuya (firma distinta)";
        else if (status == PackageInstaller.STATUS_FAILURE_STORAGE) err = "No hay espacio suficiente";
        else err = "No se pudo instalar" + (msg != null && !msg.isEmpty() ? " (" + msg + ")" : "");
        set(file.exists() ? "ready" : "available", err);
    }

    /** Al volver de Ajustes con el permiso concedido, continúa sola. */
    void resumed() {
        foreground = true;
        Intent pc = pendingConfirm;
        Activity a = host;
        if (pc != null && a != null) {
            pendingConfirm = null;
            try { a.startActivity(pc); return; } catch (Throwable e) { set("ready", "No se pudo abrir el instalador"); }
        }
        String s;
        synchronized (this) { s = state; }
        if ("permission".equals(s) && ctx.getPackageManager().canRequestPackageInstalls()) install();
        else emit();
    }

    // ---------------------------------------------------------------- http
    private static HttpURLConnection open(String url, boolean api) throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(15000);
        c.setReadTimeout(30000);
        c.setInstanceFollowRedirects(true);
        c.setRequestProperty("User-Agent", "BlueTalkie-Updater");
        if (api) c.setRequestProperty("Accept", "application/vnd.github+json");
        int code = c.getResponseCode();
        if (code / 100 != 2) { c.disconnect(); throw new IOException("HTTP " + code); }
        return c;
    }

    private static byte[] fetch(String url, boolean api) throws IOException {
        HttpURLConnection c = open(url, api);
        try {
            InputStream in = c.getInputStream();
            ByteArrayOutputStream o = new ByteArrayOutputStream();
            byte[] b = new byte[8192]; int n;
            while ((n = in.read(b)) > 0) { o.write(b, 0, n); if (o.size() > 2 * 1024 * 1024) throw new IOException("respuesta demasiado grande"); }
            in.close();
            return o.toByteArray();
        } finally { c.disconnect(); }
    }

    private static String short_(Throwable e) {
        String m = e.getMessage();
        if (e instanceof java.net.UnknownHostException) return "sin Internet";
        if (e instanceof java.net.SocketTimeoutException) return "la conexión tardó demasiado";
        return m == null || m.isEmpty() ? e.getClass().getSimpleName() : m;
    }
}
