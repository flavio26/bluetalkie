package com.flavio26.bluetalkie;

import java.io.BufferedReader;
import java.io.File;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

/** Pruebas de la versión de PC: JSON, puente HTTP/SSE, avisos de versión, audio y dos walkies de PC hablando. */
public class DeskTest {
    static int ok, fail;
    static void check(String name, boolean c) { if (c) ok++; else { fail++; System.out.println("FALLO " + name); } }

    public static void main(String[] a) throws Exception {
        json(); args(); updater(); audio(); adapters(); server(); radios();
        System.out.println("DeskTest: " + ok + " OK, " + fail + " fallos");
        System.exit(fail == 0 ? 0 : 1);
    }

    static void json() {
        Json j = Json.obj("a", 1).put2("s", "di \"hola\"\n\u2028").put2("b", true).put2("n", null).put2("l", java.util.Arrays.asList(1, "x"));
        check("json", j.toString().equals("{\"a\":1,\"s\":\"di \\\"hola\\\"\\n\\u2028\",\"b\":true,\"n\":null,\"l\":[1,\"x\"]}"));
        check("json.field", "v1 \"x\"".equals(Json.field("{\"tag_name\": \"v1 \\\"x\\\"\", \"draft\": false}", "tag_name")));
        check("json.field bool", "false".equals(Json.field("{\"tag_name\": \"v1\", \"draft\": false}", "draft")));
    }

    static void args() {
        List<Object> l = DeskServer.parseArgs("[\"Fla, \\\"vio\\\" \\u00f1\", 3, true, false, null, -1.5]");
        check("args n", l.size() == 6);
        check("args str", "Fla, \"vio\" ñ".equals(l.get(0)));
        check("args num", ((Double) l.get(1)) == 3.0 && ((Double) l.get(5)) == -1.5);
        check("args bool", Boolean.TRUE.equals(l.get(2)) && Boolean.FALSE.equals(l.get(3)) && l.get(4) == null);
        check("args vacíos", DeskServer.parseArgs("[]").isEmpty() && DeskServer.parseArgs("").isEmpty());
        check("helpers", DeskMain.num(l, 1) == 3 && DeskMain.bool(l, 2) && DeskMain.str(l, 1).equals("3") && DeskMain.num(l, 9) == 0);
    }

    static void updater() {
        String gh = "[{\"html_url\":\"x\",\"tag_name\":\"v1.1.0\",\"draft\":false,\"body\":\"apk\"}," +
                "{\"tag_name\":\"pc-v1.0.0\",\"draft\":false,\"body\":\"- uno\"}," +
                "{\"tag_name\":\"pc-v1.2.0\",\"draft\":true,\"body\":\"borrador\"}," +
                "{\"tag_name\":\"pc-v1.1.3\",\"draft\":false,\"body\":\"- dos\\n- tres\"}]";
        DeskUpdater.Release r = DeskUpdater.pick(gh, "1.0.0");
        check("pick pc", r != null && r.tag.equals("pc-v1.1.3") && r.version.equals("1.1.3") && r.notes.equals("- dos\n- tres"));
        check("pick sin pc", DeskUpdater.pick("[{\"tag_name\":\"v1.1.0\"}]", "1.0.0") == null);
        DeskUpdater u = new DeskUpdater("1.0.0");
        String info = u.info().toString();
        check("info", info.contains("\"current\":\"PC 1.0.0\"") && info.contains("\"has\":false") && u.downloadPage() == null);
    }

    static void audio() {
        short[] pcm = new short[Mixer.FRAME];
        for (int i = 0; i < pcm.length; i++) pcm[i] = (short) (8000 * Math.sin(i * 2 * Math.PI * 440 / 16000));
        for (int f : new int[] { 1, 2, 3 }) {
            byte[] b = new byte[pcm.length * 2 * f];
            DeskAudio.toBytes(pcm, f, b, (short) 0);
            short[] back = new short[pcm.length];
            DeskAudio.fromBytes(b, f, back);
            int maxErr = 0;
            for (int i = 1; i < pcm.length; i++) maxErr = Math.max(maxErr, Math.abs(back[i] - pcm[i]));
            check("audio x" + f, f == 1 ? maxErr == 0 : maxErr < 700);
        }
        short[] quiet = new short[Mixer.FRAME];
        for (int i = 0; i < quiet.length; i++) quiet[i] = (short) (1500 * Math.sin(i * 0.3));
        float g = 1f;
        for (int k = 0; k < 200; k++) { short[] c = quiet.clone(); g = DeskAudio.gain(c, g); }
        check("agc sube", g > 3.5f && g <= 4f);
        short[] loud = new short[Mixer.FRAME];
        for (int i = 0; i < loud.length; i++) loud[i] = (short) (30000 * Math.sin(i * 0.3));
        g = DeskAudio.gain(loud, g);
        check("agc baja enseguida", g <= 1.01f);
        short[] silence = new short[Mixer.FRAME];
        check("agc no sube el silencio", DeskAudio.gain(silence, 2f) == 2f);
    }

    static void adapters() {
        check("vpn", DeskWifi.virtualAdapter("Cisco AnyConnect Secure Mobility Client Virtual Miniport Adapter for Windows x64"));
        check("hyperv", DeskWifi.virtualAdapter("Hyper-V Virtual Ethernet Adapter"));
        check("wifi real", !DeskWifi.virtualAdapter("Intel(R) Wi-Fi 6 AX201 160MHz") && !DeskWifi.virtualAdapter("Realtek PCIe GbE Family Controller"));
    }

    static void server() throws Exception {
        File www = Files.createTempDirectory("btwww").toFile();
        Files.write(new File(www, "index.html").toPath(), ("<html><body>\n<script>if(!window.Native){document.write('<script src=\"src/mock.js\"><\\/script>')}</script>\n"
                + "<script src=\"src/ui.js\"></script></body></html>").getBytes(StandardCharsets.UTF_8));
        new File(www, "src").mkdirs();
        Files.write(new File(www, "src/mock.js").toPath(), "mock".getBytes(StandardCharsets.UTF_8));
        Files.write(new File(www, "src/ui.js").toPath(), "ui".getBytes(StandardCharsets.UTF_8));
        final AtomicReference<String> got = new AtomicReference<String>();
        DeskServer s = new DeskServer("tok123", www, (m, args) -> { got.set(m + args); return m.equals("connectAll") ? "2" : null; });
        s.start();
        String base = "http://127.0.0.1:" + s.port();
        String index = new String(get(base + "/?t=tok123"), StandardCharsets.UTF_8);
        check("index inyecta desk.js", index.contains("desk/desk.js") && index.contains("desk/desk.css") && !index.contains("mock.js"));
        check("ui.js servido", "ui".equals(new String(get(base + "/src/ui.js"), StandardCharsets.UTF_8)));
        check("mock.js no", code(base + "/src/mock.js", "GET", null, null) == 404);
        check("sin salir de la carpeta", code(base + "/../secret", "GET", null, null) == 404 || code(base + "/%2e%2e/x", "GET", null, null) == 404);
        check("api sin token", code(base + "/api/ptt", "POST", null, "[true]") == 403);
        check("api con token", code(base + "/api/ptt", "POST", "tok123", "[true]") == 200 && "ptt[true]".equals(got.get()));
        check("api devuelve", "2".equals(post(base + "/api/connectAll", "tok123", "[]")));
        check("sse sin token", code(base + "/events", "GET", null, null) == 403);
        // SSE: llega _ready y luego el evento emitido
        HttpURLConnection c = (HttpURLConnection) new URL(base + "/events?t=tok123").openConnection();
        c.setReadTimeout(5000);
        BufferedReader r = new BufferedReader(new InputStreamReader(c.getInputStream(), StandardCharsets.UTF_8));
        String line, all = "";
        long t0 = System.currentTimeMillis();
        while ((line = r.readLine()) != null && System.currentTimeMillis() - t0 < 5000) {
            all += line + "\n";
            if (line.contains("_ready")) { check("sse clientes", s.clientCount() == 1 && s.everConnected()); s.emit("warn", Json.obj("text", "hola ñ")); }
            if (line.contains("\"warn\"")) break;
        }
        check("sse ready+evento", all.contains("{\"t\":\"_ready\"}") && all.contains("data: {\"t\":\"warn\",\"d\":{\"text\":\"hola ñ\"}}"));
        c.disconnect();
        long t1 = System.currentTimeMillis();
        while (s.clientCount() > 0 && System.currentTimeMillis() - t1 < 9000) Thread.sleep(200); // el ping de 4 s detecta el cierre
        check("sse detecta ventana cerrada", s.clientCount() == 0);
        s.stop();
    }

    /** Dos walkies de PC en el mismo proceso: se descubren por el anuncio, se enlazan solos (autoJoin) y la voz llega. */
    static void radios() throws Exception {
        File d1 = Files.createTempDirectory("bta").toFile(), d2 = Files.createTempDirectory("btb").toFile();
        DeskRadio a = new DeskRadio(new DeskPrefs(d1), 47142, 0), b = new DeskRadio(new DeskPrefs(d2), 47142, 0);
        a.setProfile("PC A", 2, 3); b.setProfile("PC B", 5, 3);
        a.start(); b.start();
        // anuncio inyectado (en una red real llega por broadcast UDP; aquí por 127.0.0.1)
        WifiBeacon wb = WifiBeacon.decode(WifiBeacon.encode(b.nodeId(), b.wifi.tcpPort(), 3, 5, "PC B"), 14 + 4);
        a.wifi.onBeacon(wb, "127.0.0.1");
        long t0 = System.currentTimeMillis();
        while (!(a.mesh.isDirect(b.nodeId()) && b.mesh.isDirect(a.nodeId())) && System.currentTimeMillis() - t0 < 15000) Thread.sleep(100);
        check("enlace automático", a.mesh.isDirect(b.nodeId()) && b.mesh.isDirect(a.nodeId()));
        boolean named = false;
        for (Mesh.Node n : b.mesh.roster()) if (n.id == a.nodeId() && n.name.equals("PC A") && n.channel == 3) named = true;
        check("perfil por la malla", named);
        // voz: TALK_START + audio directo (sin depender de que haya micrófono)
        a.mesh.broadcast(Proto.control(Proto.TALK_START, a.nodeId(), a.mesh.nextSeq(), 3, 7));
        short[] pcm = new short[Mixer.FRAME];
        for (int i = 0; i < pcm.length; i++) pcm[i] = (short) (9000 * Math.sin(i * 0.2));
        byte[] enc = new byte[Adpcm.encodedSize(Mixer.FRAME)];
        Adpcm.State st = new Adpcm.State();
        for (int k = 0; k < 3; k++) {
            int n = Adpcm.encode(pcm, 0, Mixer.FRAME, st, enc, 0);
            a.mesh.broadcast(Proto.audio(a.nodeId(), a.mesh.nextSeq(), 3, 7, k, enc, n));
        }
        t0 = System.currentTimeMillis();
        while (!b.mixer.hasStream(a.nodeId()) && System.currentTimeMillis() - t0 < 3000) Thread.sleep(20);
        check("la voz llega al otro PC", b.mixer.hasStream(a.nodeId()));
        // canal distinto: no se oye
        b.setProfile("PC B", 5, 4);
        a.mesh.broadcast(Proto.control(Proto.TALK_START, a.nodeId(), a.mesh.nextSeq(), 3, 8));
        int n = Adpcm.encode(pcm, 0, Mixer.FRAME, st, enc, 0);
        b.mixer.end(a.nodeId());
        Thread.sleep(300);
        a.mesh.broadcast(Proto.audio(a.nodeId(), a.mesh.nextSeq(), 3, 8, 9, enc, n));
        Thread.sleep(400);
        check("otro canal no suena", b.mixer.queued(a.nodeId()) == 0);
        // eventos para la interfaz: el PC se presenta como walkie Wi-Fi de escritorio
        final StringBuilder ev = new StringBuilder();
        b.setUi((t, d) -> { synchronized (ev) { ev.append(t).append(' ').append(d).append('\n'); } });
        b.emitAll();
        String e; synchronized (ev) { e = ev.toString(); }
        check("estado desktop", e.contains("\"desktop\":true") && e.contains("\"btOn\":false"));
        check("roster vía wifi", e.contains("\"via\":\"wifi\"") && e.contains("\"name\":\"PC A\""));
        check("volumen", e.contains("volume {\"v\":10,\"max\":15}"));
        // apagado: despedida y cierre de enlaces
        a.shutdown();
        t0 = System.currentTimeMillis();
        while (b.mesh.isDirect(a.nodeId()) && System.currentTimeMillis() - t0 < 3000) Thread.sleep(50);
        check("apagado cierra el enlace", !b.mesh.isDirect(a.nodeId()));
        b.shutdown();
        check("prefs guardadas", new String(Files.readAllBytes(new File(d2, "prefs.properties").toPath()), StandardCharsets.ISO_8859_1).contains("name=PC B"));
    }

    // ---------------------------------------------------------------- http
    static byte[] get(String u) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(u).openConnection();
        try (InputStream in = c.getInputStream()) { return DeskServer.readAll(in); }
    }
    static int code(String u, String method, String token, String body) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(u).openConnection();
        c.setRequestMethod(method);
        if (token != null) c.setRequestProperty("X-BT-Token", token);
        if (body != null) { c.setDoOutput(true); try (OutputStream o = c.getOutputStream()) { o.write(body.getBytes(StandardCharsets.UTF_8)); } }
        int r = c.getResponseCode(); c.disconnect(); return r;
    }
    static String post(String u, String token, String body) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(u).openConnection();
        c.setRequestMethod("POST"); c.setRequestProperty("X-BT-Token", token); c.setDoOutput(true);
        try (OutputStream o = c.getOutputStream()) { o.write(body.getBytes(StandardCharsets.UTF_8)); }
        try (InputStream in = c.getInputStream()) { return new String(DeskServer.readAll(in), StandardCharsets.UTF_8); }
    }
}
