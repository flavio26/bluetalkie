package com.flavio26.bluetalkie;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Servidor HTTP local (solo 127.0.0.1) que sirve la misma interfaz web de la app y hace de
 * puente: POST /api/<método> = window.Native.<método>(...), GET /events = eventos (SSE) -> BT.onNative.
 */
final class DeskServer {
    interface Api { String call(String method, List<Object> args) throws Exception; }

    private final HttpServer http;
    private final String token;
    private final File wwwDir;      // null = recursos del jar (/www)
    private final Api api;
    private final List<Client> clients = new CopyOnWriteArrayList<Client>();
    private final ExecutorService sender = Executors.newSingleThreadExecutor(r -> { Thread t = new Thread(r, "sse"); t.setDaemon(true); return t; });
    private volatile long lastClientAt = System.currentTimeMillis();
    private volatile boolean everConnected;

    static final class Client {
        final OutputStream out; final CountDownLatch done = new CountDownLatch(1);
        Client(OutputStream o) { out = o; }
    }

    DeskServer(String token, File wwwDir, Api api) throws IOException {
        this.token = token; this.wwwDir = wwwDir; this.api = api;
        http = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 32);
        http.setExecutor(Executors.newCachedThreadPool(r -> { Thread t = new Thread(r, "http"); t.setDaemon(true); return t; }));
        http.createContext("/", this::handle);
    }

    void start() {
        http.start();
        Thread ping = new Thread(() -> {
            while (true) {
                try { Thread.sleep(4000); } catch (InterruptedException e) { return; }
                sendRaw(": ping\n\n");
            }
        }, "sse-ping");
        ping.setDaemon(true); ping.start();
    }

    void stop() { try { http.stop(0); } catch (Throwable ignored) {} }
    int port() { return http.getAddress().getPort(); }
    String url() { return "http://127.0.0.1:" + port() + "/?t=" + token; }

    int clientCount() { return clients.size(); }
    boolean everConnected() { return everConnected; }
    /** Momento en que se fue el último cliente (o arrancó el servidor). */
    long lastClientAt() { return clients.isEmpty() ? lastClientAt : System.currentTimeMillis(); }

    /** Evento hacia la interfaz: BT.onNative(type, data). */
    void emit(String type, Object data) {
        StringBuilder b = new StringBuilder("data: {\"t\":");
        Json.quote(b, type);
        b.append(",\"d\":"); Json.write(b, data); b.append("}\n\n");
        sendRaw(b.toString());
    }

    private void sendRaw(final String s) {
        if (clients.isEmpty()) return;
        sender.execute(() -> {
            byte[] bytes = s.getBytes(StandardCharsets.UTF_8);
            for (Client c : clients) {
                try { c.out.write(bytes); c.out.flush(); }
                catch (Throwable e) { drop(c); }
            }
        });
    }

    private void drop(Client c) {
        if (clients.remove(c)) { lastClientAt = System.currentTimeMillis(); c.done.countDown(); }
    }

    // ---------------------------------------------------------------- rutas
    private void handle(HttpExchange ex) throws IOException {
        try {
            String path = ex.getRequestURI().getPath();
            ex.getResponseHeaders().set("Cache-Control", "no-store");
            ex.getResponseHeaders().set("X-Content-Type-Options", "nosniff");
            if (path.startsWith("/api/")) { api(ex, path.substring(5)); return; }
            if (path.equals("/events")) { events(ex); return; }
            if (!"GET".equals(ex.getRequestMethod())) { send(ex, 405, "text/plain", new byte[0]); return; }
            if (path.equals("/") || path.equals("/index.html")) { send(ex, 200, "text/html; charset=utf-8", index()); return; }
            if (path.equals("/favicon.ico")) path = "/icons/icon-48.png";
            byte[] data = asset(path);
            if (data == null) { send(ex, 404, "text/plain", "no".getBytes(StandardCharsets.UTF_8)); return; }
            send(ex, 200, type(path), data);
        } catch (Throwable e) {
            try { send(ex, 500, "text/plain", String.valueOf(e).getBytes(StandardCharsets.UTF_8)); } catch (Throwable ignored) {}
        } finally {
            if (!ex.getRequestURI().getPath().equals("/events")) ex.close();
        }
    }

    private boolean authorized(HttpExchange ex) {
        String t = ex.getRequestHeaders().getFirst("X-BT-Token");
        if (t == null) {
            String q = ex.getRequestURI().getRawQuery();
            if (q != null) for (String kv : q.split("&")) if (kv.startsWith("t=")) t = kv.substring(2);
        }
        return token.equals(t);
    }

    private void api(HttpExchange ex, String method) throws IOException {
        if (!"POST".equals(ex.getRequestMethod()) || !authorized(ex)) { send(ex, 403, "text/plain", new byte[0]); return; }
        String body = new String(readAll(ex.getRequestBody()), StandardCharsets.UTF_8);
        String r;
        try { r = api.call(method, parseArgs(body)); }
        catch (Throwable e) { send(ex, 500, "text/plain", String.valueOf(e).getBytes(StandardCharsets.UTF_8)); return; }
        send(ex, 200, "application/json; charset=utf-8", (r == null ? "null" : r).getBytes(StandardCharsets.UTF_8));
    }

    private void events(HttpExchange ex) throws IOException {
        if (!authorized(ex)) { send(ex, 403, "text/plain", new byte[0]); ex.close(); return; }
        ex.getResponseHeaders().set("Content-Type", "text/event-stream; charset=utf-8");
        ex.sendResponseHeaders(200, 0);
        Client c = new Client(ex.getResponseBody());
        clients.add(c);
        everConnected = true;
        final byte[] hi = "retry: 1000\n\ndata: {\"t\":\"_ready\"}\n\n".getBytes(StandardCharsets.UTF_8);
        sender.execute(() -> { try { c.out.write(hi); c.out.flush(); } catch (Throwable e) { drop(c); } });
        try { c.done.await(); } catch (InterruptedException ignored) {}
        try { ex.close(); } catch (Throwable ignored) {}
    }

    private byte[] index() throws IOException {
        byte[] raw = asset("/index.html");
        if (raw == null) throw new IOException("falta index.html");
        String s = new String(raw, StandardCharsets.UTF_8);
        String inject = "<link rel=\"stylesheet\" href=\"desk/desk.css\"><script src=\"desk/desk.js\"></script>";
        String out = s.replaceFirst("<script>if\\(!window\\.Native\\)[^\\n]*</script>", java.util.regex.Matcher.quoteReplacement(inject));
        if (out.equals(s)) out = s.replace("<script src=\"src/ui.js\"></script>", inject + "<script src=\"src/ui.js\"></script>");
        return out.getBytes(StandardCharsets.UTF_8);
    }

    byte[] asset(String path) throws IOException {
        if (path.contains("..") || path.contains("\\") || path.contains(":")) return null;
        if (path.endsWith("/mock.js")) return null; // el simulador del navegador no se sirve en el PC
        if (wwwDir != null) {
            File f = new File(wwwDir, path.substring(1));
            if (!f.isFile()) return null;
            try (InputStream in = new FileInputStream(f)) { return readAll(in); }
        }
        try (InputStream in = DeskServer.class.getResourceAsStream("/www" + path)) { return in == null ? null : readAll(in); }
    }

    static String type(String p) {
        String l = p.toLowerCase();
        if (l.endsWith(".html")) return "text/html; charset=utf-8";
        if (l.endsWith(".js")) return "text/javascript; charset=utf-8";
        if (l.endsWith(".css")) return "text/css; charset=utf-8";
        if (l.endsWith(".png")) return "image/png";
        if (l.endsWith(".svg")) return "image/svg+xml";
        if (l.endsWith(".jpg") || l.endsWith(".jpeg")) return "image/jpeg";
        if (l.endsWith(".webp")) return "image/webp";
        if (l.endsWith(".woff2")) return "font/woff2";
        if (l.endsWith(".json")) return "application/json";
        return "application/octet-stream";
    }

    private static void send(HttpExchange ex, int code, String type, byte[] body) throws IOException {
        ex.getResponseHeaders().set("Content-Type", type);
        ex.sendResponseHeaders(code, body.length == 0 ? -1 : body.length);
        if (body.length > 0) { OutputStream o = ex.getResponseBody(); o.write(body); o.close(); }
    }

    static byte[] readAll(InputStream in) throws IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        byte[] buf = new byte[8192]; int n;
        while ((n = in.read(buf)) > 0) b.write(buf, 0, n);
        return b.toByteArray();
    }

    /** Argumentos: array JSON de cadenas, números, true/false/null (lo que manda desk.js). */
    static List<Object> parseArgs(String s) {
        List<Object> out = new ArrayList<Object>();
        if (s == null) return out;
        s = s.trim();
        if (!s.startsWith("[")) return out;
        int i = 1;
        while (i < s.length()) {
            char c = s.charAt(i);
            if (c == ']' ) break;
            if (c == ',' || Character.isWhitespace(c)) { i++; continue; }
            if (c == '"') {
                StringBuilder b = new StringBuilder();
                for (i = i + 1; i < s.length(); i++) {
                    char ch = s.charAt(i);
                    if (ch == '"') { i++; break; }
                    if (ch == '\\' && i + 1 < s.length()) {
                        char n = s.charAt(++i);
                        switch (n) {
                            case 'n': b.append('\n'); break; case 'r': b.append('\r'); break; case 't': b.append('\t'); break;
                            case 'b': b.append('\b'); break; case 'f': b.append('\f'); break;
                            case 'u': b.append((char) Integer.parseInt(s.substring(i + 1, i + 5), 16)); i += 4; break;
                            default: b.append(n);
                        }
                    } else b.append(ch);
                }
                out.add(b.toString());
                continue;
            }
            int e = i;
            while (e < s.length() && ",]".indexOf(s.charAt(e)) < 0) e++;
            String tok = s.substring(i, e).trim();
            i = e;
            if (tok.equals("true")) out.add(Boolean.TRUE);
            else if (tok.equals("false")) out.add(Boolean.FALSE);
            else if (tok.equals("null")) out.add(null);
            else { try { out.add(Double.parseDouble(tok)); } catch (NumberFormatException ex) { out.add(tok); } }
        }
        return out;
    }
}
