package com.flavio26.bluetalkie;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;

/**
 * Aviso de versión nueva del walkie de PC: busca en las releases de GitHub la etiqueta
 * "pc-vX.Y.Z" más alta. No instala nada: "Descargar" abre la página de la versión.
 */
final class DeskUpdater {
    interface Listener { void onUpdate(Json info); }

    static final String API = "https://api.github.com/repos/flavio26/bluetalkie/releases?per_page=30";
    static final String PAGE = "https://github.com/flavio26/bluetalkie/releases/tag/";
    static final String PREFIX = "pc-v";
    private static final long AUTO_EVERY = 6L * 3600 * 1000;

    private final String current;
    private volatile Listener listener;
    private String state = "idle", latest = "", notes = "", error = "", tag = "";
    private long lastCheck;

    DeskUpdater(String current) { this.current = current; }

    void setListener(Listener l) { listener = l; }

    synchronized Json info() {
        return Json.obj("state", state).put2("current", "PC " + current).put2("latest", latest).put2("has", has())
                .put2("progress", 0).put2("size", 0).put2("notes", notes).put2("error", error);
    }

    synchronized boolean has() { return !latest.isEmpty() && Versions.newer(latest, current); }

    /** Búsqueda en segundo plano; manual = pulsada por el usuario (si no, como mucho cada 6 h). */
    void check(final boolean manual) {
        synchronized (this) {
            if ("checking".equals(state)) return;
            if (!manual && System.currentTimeMillis() - lastCheck < AUTO_EVERY) return;
            lastCheck = System.currentTimeMillis();
            state = "checking"; error = "";
        }
        emit();
        Thread t = new Thread(() -> {
            try {
                String json = get(API);
                Release r = pick(json, current);
                synchronized (this) {
                    if (r != null) { latest = r.version; notes = r.notes; tag = r.tag; }
                    state = has() ? "available" : "none";
                }
            } catch (UnknownHostException e) {
                synchronized (this) { state = has() ? "available" : "offline"; error = manual ? "Sin conexión a Internet: no se pudo buscar" : ""; }
            } catch (Throwable e) {
                synchronized (this) { state = has() ? "available" : "error"; error = manual ? "No se pudo comprobar si hay versión nueva" : ""; }
            }
            emit();
        }, "update-check");
        t.setDaemon(true);
        t.start();
    }

    /** URL de la página de descarga de la versión nueva (o null). */
    synchronized String downloadPage() { return has() && !tag.isEmpty() ? PAGE + tag : null; }

    static final class Release { String tag, version, notes = ""; }

    /** La release "pc-v..." más alta que no sea borrador. Puro, para probarlo sin red. */
    static Release pick(String json, String current) {
        Release best = null;
        if (json == null) return null;
        int at = 0;
        while (true) {
            int k = json.indexOf("\"tag_name\"", at);
            if (k < 0) break;
            int next = json.indexOf("\"tag_name\"", k + 10);
            String obj = json.substring(k, next < 0 ? json.length() : next);
            at = k + 10;
            String tag = Json.field(obj, "tag_name");
            if (tag == null || !tag.toLowerCase().startsWith(PREFIX)) continue;
            if ("true".equals(Json.field(obj, "draft"))) continue;
            String ver = tag.substring(PREFIX.length());
            if (Versions.parse(ver).length == 0) continue;
            if (best == null || Versions.compare(ver, best.version) > 0) {
                best = new Release(); best.tag = tag; best.version = ver;
                String body = Json.field(obj, "body");
                best.notes = body == null ? "" : body;
            }
        }
        return best;
    }

    private static String get(String url) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(8000); c.setReadTimeout(12000);
        c.setRequestProperty("Accept", "application/vnd.github+json");
        c.setRequestProperty("User-Agent", "BlueTalkie-PC");
        try (InputStream in = c.getInputStream()) {
            if (c.getResponseCode() != 200) throw new IllegalStateException("HTTP " + c.getResponseCode());
            ByteArrayOutputStream b = new ByteArrayOutputStream();
            byte[] buf = new byte[16384]; int n;
            while ((n = in.read(buf)) > 0) { b.write(buf, 0, n); if (b.size() > 4 << 20) break; }
            return new String(b.toByteArray(), StandardCharsets.UTF_8);
        } finally { c.disconnect(); }
    }

    private void emit() { Listener l = listener; if (l != null) l.onUpdate(info()); }
}
