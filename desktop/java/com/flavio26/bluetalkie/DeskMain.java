package com.flavio26.bluetalkie;

import java.io.File;
import java.io.FileOutputStream;
import java.io.PrintStream;
import java.io.RandomAccessFile;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.List;

/**
 * BlueTalkie para PC (Windows): el walkie por la red local con la misma interfaz que el móvil.
 * Arranca la radio, el servidor local y abre la interfaz en una ventana de Edge/Chrome en modo app.
 * Al cerrar la ventana (o "Apagar la radio") se despide de la malla y termina.
 */
public final class DeskMain {
    public static final String VERSION = "1.0.0";

    private static DeskRadio radio;
    private static DeskServer server;
    private static Process window;
    private static volatile boolean quitting;

    public static void main(String[] argv) throws Exception {
        String data = null, www = null; boolean noBrowser = false; int udp = 0, tcp = 0;
        for (int i = 0; i < argv.length; i++) {
            String a = argv[i];
            if (a.equals("--data") && i + 1 < argv.length) data = argv[++i];
            else if (a.equals("--www") && i + 1 < argv.length) www = argv[++i];
            else if (a.equals("--udp") && i + 1 < argv.length) udp = Integer.parseInt(argv[++i]);
            else if (a.equals("--tcp") && i + 1 < argv.length) tcp = Integer.parseInt(argv[++i]);
            else if (a.equals("--no-browser")) noBrowser = true;
        }
        File dir = data != null ? new File(data) : defaultDir();
        dir.mkdirs();
        File urlFile = new File(dir, "url.txt");

        // una sola copia por perfil: si ya está abierta, solo se le abre la ventana
        RandomAccessFile lockFile = new RandomAccessFile(new File(dir, "instance.lock"), "rw");
        FileLock lock = lockFile.getChannel().tryLock();
        if (lock == null) {
            try { if (!noBrowser) openWindow(new String(Files.readAllBytes(urlFile.toPath()), StandardCharsets.UTF_8).trim(), dir); } catch (Throwable ignored) {}
            System.exit(0);
            return;
        }

        try {
            PrintStream log = new PrintStream(new FileOutputStream(new File(dir, "log.txt"), false), true, "UTF-8");
            System.setErr(log);
            if (System.console() == null) System.setOut(log);
        } catch (Throwable ignored) {}
        log("BlueTalkie PC " + VERSION + " · Java " + System.getProperty("java.version"));

        DeskPrefs prefs = new DeskPrefs(dir);
        radio = new DeskRadio(prefs, udp, tcp);
        final DeskUpdater upd = new DeskUpdater(VERSION);
        byte[] rnd = new byte[16]; new SecureRandom().nextBytes(rnd);
        String token = Versions.hex(rnd);
        server = new DeskServer(token, www == null ? null : new File(www), (m, a) -> api(m, a, upd));
        radio.setUi(server::emit);
        upd.setListener(info -> server.emit("update", info));
        radio.start();
        server.start();
        Files.write(urlFile.toPath(), server.url().getBytes(StandardCharsets.UTF_8));
        log("interfaz en " + server.url() + " · nodo " + Integer.toHexString(radio.nodeId()) + " · tcp " + radio.wifi.tcpPort());
        System.out.println("URL " + server.url());

        Runtime.getRuntime().addShutdownHook(new Thread(() -> { try { radio.shutdown(); } catch (Throwable ignored) {} }));

        Thread later = new Thread(() -> { try { Thread.sleep(8000); } catch (InterruptedException ignored) {} upd.check(false); }, "update-later");
        later.setDaemon(true); later.start();

        if (noBrowser) { while (!quitting) Thread.sleep(1000); return; } // pruebas: sin ventana
        window = openWindow(server.url(), dir);
        long t0 = System.currentTimeMillis();
        boolean retried = false;
        while (!quitting) {
            Thread.sleep(1000);
            long now = System.currentTimeMillis();
            if (server.everConnected()) {
                // ventana cerrada: sin clientes durante 8 s (una recarga tarda menos de 1 s)
                if (server.clientCount() == 0 && now - server.lastClientAt() > 8000) { log("ventana cerrada"); quit(); }
            } else if (!retried && now - t0 > 40000) {
                retried = true; log("la ventana no se conectó: se abre en el navegador");
                browse(server.url());
            } else if (now - t0 > 180000) { log("sin interfaz: se cierra"); quit(); }
        }
    }

    static File defaultDir() {
        String app = System.getenv("APPDATA");
        return new File(app != null ? app : System.getProperty("user.home"), "BlueTalkie");
    }

    static void log(String s) { System.err.println(new java.util.Date() + "  " + s); }

    static synchronized void quit() {
        if (quitting) return;
        quitting = true;
        new Thread(() -> {
            try { radio.shutdown(); } catch (Throwable ignored) {}
            try { server.stop(); } catch (Throwable ignored) {}
            Process w = window;
            if (w != null) { try { w.descendants().forEach(ProcessHandle::destroy); w.destroy(); } catch (Throwable ignored) {} }
            System.exit(0);
        }, "quit").start();
    }

    // ---------------------------------------------------------------- puente window.Native
    static String api(String m, List<Object> a, DeskUpdater upd) throws Exception {
        switch (m) {
            case "perms": return "\"{\\\"ok\\\":true}\"";
            case "requestPerms": server.emit("perms", Json.obj("ok", true)); return null;
            case "openAppSettings": case "openBluetoothSettings": case "enableBluetooth":
                browse("ms-settings:network-status"); return null;
            case "hello":
                radio.emitAll();
                server.emit("perms", Json.obj("ok", true));
                server.emit("update", upd.info());
                return null;
            case "updateInfo": { StringBuilder b = new StringBuilder(); Json.quote(b, upd.info().toString()); return b.toString(); }
            case "checkUpdate": upd.check(true); return null;
            case "startUpdate": { String u = upd.downloadPage(); if (u != null) browse(u); return null; }
            case "setProfile": radio.setProfile(str(a, 0), num(a, 1), num(a, 2)); return null;
            case "setOptions": radio.setOptions(bool(a, 0), bool(a, 1), bool(a, 2)); return null;
            case "scan": radio.emitState(); radio.emitPeers(); return null;
            case "connect": radio.connect(str(a, 0)); return null;
            case "connectAll": return String.valueOf(radio.connectAll());
            case "disconnect": try { radio.disconnect((int) Long.parseLong(str(a, 0), 16)); } catch (Throwable ignored) {} return null;
            case "ptt": radio.ptt(bool(a, 0)); return null;
            case "call": radio.call(); return null;
            case "setVolume": radio.setVolume(num(a, 0)); return null;
            case "haptic": return null;
            case "powerOff": quit(); return null;
            default: throw new IllegalArgumentException("método desconocido " + m);
        }
    }

    static String str(List<Object> a, int i) { Object o = i < a.size() ? a.get(i) : null; return o == null ? "" : o instanceof Double ? String.valueOf(((Double) o).intValue()) : String.valueOf(o); }
    static int num(List<Object> a, int i) { Object o = i < a.size() ? a.get(i) : null; if (o instanceof Number) return ((Number) o).intValue(); try { return Integer.parseInt(String.valueOf(o)); } catch (Throwable e) { return 0; } }
    static boolean bool(List<Object> a, int i) { Object o = i < a.size() ? a.get(i) : null; return o instanceof Boolean ? (Boolean) o : "true".equals(String.valueOf(o)); }

    // ---------------------------------------------------------------- ventana
    static File findBrowser() {
        List<String> c = new ArrayList<String>();
        for (String env : new String[] { "ProgramFiles(x86)", "ProgramFiles", "LOCALAPPDATA" }) {
            String base = System.getenv(env);
            if (base == null) continue;
            c.add(base + "\\Microsoft\\Edge\\Application\\msedge.exe");
            c.add(base + "\\Google\\Chrome\\Application\\chrome.exe");
            c.add(base + "\\BraveSoftware\\Brave-Browser\\Application\\brave.exe");
        }
        for (String p : c) { File f = new File(p); if (f.isFile()) return f; }
        return null;
    }

    static Process openWindow(String url, File dir) {
        File b = findBrowser();
        if (b != null) {
            try {
                List<String> cmd = new ArrayList<String>();
                cmd.add(b.getAbsolutePath());
                cmd.add("--app=" + url);
                cmd.add("--user-data-dir=" + new File(dir, "ventana").getAbsolutePath());
                cmd.add("--window-size=440,920");
                cmd.add("--no-first-run"); cmd.add("--no-default-browser-check");
                cmd.add("--disable-features=Translate,msEdgeSidebarV2,msUndersideButton");
                cmd.add("--autoplay-policy=no-user-gesture-required");
                return new ProcessBuilder(cmd).redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
            } catch (Throwable e) { log("no se pudo abrir " + b + ": " + e); }
        }
        browse(url);
        return null;
    }

    static void browse(String url) {
        try { new ProcessBuilder("rundll32", "url.dll,FileProtocolHandler", url).start(); }
        catch (Throwable e) {
            try { java.awt.Desktop.getDesktop().browse(new java.net.URI(url)); } catch (Throwable ignored) {}
        }
    }
}
