package com.flavio26.bluetalkie;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;
import android.os.VibrationEffect;
import android.os.Vibrator;

import org.json.JSONArray;
import org.json.JSONObject;

import java.security.SecureRandom;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** El walkie: une Bluetooth (BtTransport), Wi-Fi local (WifiTransport), la malla (Mesh) y el audio (AudioIO + Mixer). */
final class Radio implements BtTransport.Callback, Mesh.Listener {

    interface Ui { void emit(String type, JSONObject data); }
    interface Notifier { void update(String text); }

    static final int CHANNELS = 16, MAX_TX_MS = 60000;
    private static Radio instance;

    static synchronized Radio get(Context c) {
        if (instance == null) instance = new Radio(c.getApplicationContext());
        return instance;
    }

    private final Context ctx;
    private final SharedPreferences prefs;
    private final Handler main = new Handler(Looper.getMainLooper());
    final Mesh mesh;
    final Mixer mixer = new Mixer();
    final AudioIO audio = new AudioIO(mixer);
    final BtTransport bt;
    final WifiTransport wifi;
    private volatile Ui ui;
    volatile Notifier notifier;

    private final int nodeId;
    private String name;
    private int color, channel;
    private boolean radioFx, roger, autoJoin, vibrate;
    private final Set<Integer> favorites = new HashSet<Integer>();
    private final Map<String, Long> lastAttempt = new java.util.concurrent.ConcurrentHashMap<String, Long>(); // UI (puente JS) y temporizador

    static final class Talker { int id, channel, session; String name = ""; int color; long lastAudio, since; }
    private final Map<Integer, Talker> talkers = new HashMap<Integer, Talker>();
    private Set<Integer> lastMembers = new HashSet<Integer>();

    private volatile boolean started, ptt;
    private int session;
    private long pttSince;
    private Adpcm.State enc = new Adpcm.State();
    private int audioIndex;
    private volatile int txLevel;
    private final byte[] encBuf = new byte[Adpcm.encodedSize(Mixer.FRAME)];
    private boolean peersDirty, rosterDirty;

    private Radio(Context ctx) {
        this.ctx = ctx;
        prefs = ctx.getSharedPreferences("bluetalkie", Context.MODE_PRIVATE);
        int id = prefs.getInt("nodeId", 0);
        if (id == 0) { id = new SecureRandom().nextInt() | 1; prefs.edit().putInt("nodeId", id).apply(); }
        nodeId = id;
        name = prefs.getString("name", "Walkie-" + Integer.toHexString(id & 0xFFFF).toUpperCase());
        color = prefs.getInt("color", 0);
        channel = clampCh(prefs.getInt("channel", 1));
        radioFx = prefs.getBoolean("radioFx", true);
        roger = prefs.getBoolean("roger", true);
        autoJoin = prefs.getBoolean("autoJoin", false);
        vibrate = prefs.getBoolean("vibrate", true);
        for (String s : prefs.getStringSet("favorites", new HashSet<String>())) {
            try { favorites.add((int) Long.parseLong(s, 16)); } catch (Throwable ignored) {}
        }
        mesh = new Mesh(nodeId, new Mesh.Clock() { public long now() { return System.currentTimeMillis(); } });
        mesh.setListener(this);
        mesh.setProfile(name, color, channel);
        mixer.setRadio(radioFx);
        bt = new BtTransport(ctx, this);
        bt.setProfile(nodeId, name, color, channel);
        wifi = new WifiTransport(ctx, this);
        wifi.setProfile(nodeId, name, color, channel);
    }

    static int clampCh(int c) { return c < 1 ? 1 : c > CHANNELS ? CHANNELS : c; }

    void setUi(Ui u) { ui = u; emitAll(); }

    private final Runnable stopLinks = new Runnable() { public void run() { bt.stop(); wifi.stop(); } };

    synchronized void start() {
        main.removeCallbacks(stopLinks); // apagar y encender rápido: que la parada pendiente no apague la radio ya encendida
        if (!started) {
            started = true;
            audio.startPlayback();
            main.post(tick);
            main.post(fastTick);
        }
        if (bt.enabled()) bt.start();
        wifi.start(); // la Wi-Fi local funciona aunque el Bluetooth esté apagado
        emitState();
    }

    synchronized void shutdown() {
        if (ptt) ptt(false);
        try { mesh.bye(); } catch (Throwable ignored) {}
        main.postDelayed(stopLinks, 150);
        audio.stopPlayback();
        main.removeCallbacks(tick); main.removeCallbacks(fastTick);
        started = false;
    }

    /** El Bluetooth se ha encendido o apagado desde el sistema. */
    void onBluetoothState(boolean on) {
        if (on && started) bt.start();
        if (!on) bt.stop();
        emitState(); emitPeers();
    }

    // ---------------------------------------------------------------- acciones de la interfaz
    synchronized void setProfile(String n, int col, int ch) {
        n = n == null ? "" : n.trim();
        if (n.length() == 0) n = name;
        if (n.length() > 20) n = n.substring(0, 20);
        boolean chChanged = clampCh(ch) != channel;
        name = n; color = Math.max(0, Math.min(15, col)); channel = clampCh(ch);
        prefs.edit().putString("name", name).putInt("color", color).putInt("channel", channel).apply();
        mesh.setProfile(name, color, channel);
        bt.setProfile(nodeId, name, color, channel);
        wifi.setProfile(nodeId, name, color, channel);
        if (chChanged) {
            synchronized (talkers) { for (Integer id : talkers.keySet()) mixer.end(id); talkers.clear(); }
            emitRx();
        }
        rosterDirty = true;
        emitState();
    }

    synchronized void setOptions(boolean fx, boolean rog, boolean auto, boolean vib) {
        radioFx = fx; roger = rog; autoJoin = auto; vibrate = vib;
        mixer.setRadio(fx);
        prefs.edit().putBoolean("radioFx", fx).putBoolean("roger", rog).putBoolean("autoJoin", auto).putBoolean("vibrate", vib).apply();
        emitState();
    }

    void setVolume(float v) { mixer.setVolume(v); }

    synchronized void ptt(boolean down) {
        if (down == ptt) return;
        if (down) {
            ptt = true; pttSince = System.currentTimeMillis();
            session = (session + 1) & 0xFFFF;
            enc = new Adpcm.State(); audioIndex = 0;
            mixer.setMuted(true);
            mixer.play(Sfx.txStart());
            mesh.broadcast(Proto.control(Proto.TALK_START, nodeId, mesh.nextSeq(), channel, session));
            audio.startMic(new AudioIO.MicSink() {
                public void onMicFrame(short[] pcm, int level) { sendVoice(pcm, level); }
            });
            if (talkingOnMyChannel() > 0) emit("warn", obj("text", "Canal ocupado: estáis hablando a la vez"));
        } else {
            ptt = false;
            audio.stopMic();
            mesh.broadcast(Proto.control(Proto.TALK_END, nodeId, mesh.nextSeq(), channel, session));
            mixer.setMuted(false);
            if (roger) mixer.play(Sfx.txEnd());
            txLevel = 0;
        }
        emitState();
    }

    private void sendVoice(short[] pcm, int level) {
        int n;
        int idx, ch, ses;
        synchronized (this) {
            if (!ptt) return;
            n = Adpcm.encode(pcm, 0, Mixer.FRAME, enc, encBuf, 0);
            idx = audioIndex++ & 0xFFFF; ch = channel; ses = session;
        }
        txLevel = level;
        mesh.broadcast(Proto.audio(nodeId, mesh.nextSeq(), ch, ses, idx, encBuf, n));
    }

    void call() {
        mesh.broadcast(Proto.control(Proto.CALL, nodeId, mesh.nextSeq(), channel, 0));
        mixer.play(Sfx.call());
    }

    void connect(String key) {
        BtTransport.Peer p = peer(key);
        if (p == null) return;
        if (p.nodeId != 0) { synchronized (favorites) { favorites.add(p.nodeId); } saveFavorites(); }
        // si el mismo walkie está también en la Wi-Fi, mejor por ahí (más alcance y calidad)
        BtTransport.Peer w = "wifi".equals(p.transport) ? p : wifiPeer(p.nodeId);
        if (w != null && System.currentTimeMillis() - w.seen < 6000 && !wifi.failing(w)) p = w;
        lastAttempt.put(p.key, System.currentTimeMillis());
        dial(p, false);
        if ("wifi".equals(p.transport)) {
            // si por Wi-Fi no entra (router que aísla móviles), probar por Bluetooth sin que el usuario tenga que hacer nada
            final int id = p.nodeId;
            main.postDelayed(new Runnable() { public void run() {
                if (mesh.isDirect(id)) return;
                BtTransport.Peer b = blePeer(id);
                if (b != null && !b.connecting) { lastAttempt.put(b.key, System.currentTimeMillis()); bt.connect(b.key); }
            } }, 6500);
        }
    }

    private BtTransport.Peer blePeer(int id) {
        if (id == 0) return null;
        for (BtTransport.Peer b : bt.peers()) if ("ble".equals(b.transport) && b.nodeId == id) return b;
        return null;
    }

    private BtTransport.Peer peer(String key) {
        return key != null && key.startsWith("wifi:") ? wifi.peer(key) : bt.peer(key);
    }

    private BtTransport.Peer wifiPeer(int id) {
        if (id == 0) return null;
        return wifi.peer("wifi:" + Integer.toHexString(id));
    }

    private void dial(BtTransport.Peer p, boolean quiet) {
        if ("wifi".equals(p.transport)) wifi.connect(p.key, quiet); else bt.connect(p.key);
    }

    /** Todos los walkies vistos, por Wi-Fi o Bluetooth (BLE), con la Wi-Fi primero. */
    private List<BtTransport.Peer> reachable() {
        List<BtTransport.Peer> out = new java.util.ArrayList<BtTransport.Peer>(wifi.peers());
        Set<Integer> onWifi = new HashSet<Integer>();
        long now = System.currentTimeMillis();
        for (BtTransport.Peer p : out) if (now - p.seen < 6000 && !wifi.failing(p)) onWifi.add(p.nodeId);
        for (BtTransport.Peer p : bt.peers()) if ("ble".equals(p.transport) && !onWifi.contains(p.nodeId)) out.add(p);
        return out;
    }

    /** ¿El enlace directo con este nodo va por Bluetooth? (para pasarlo a Wi-Fi si se puede) */
    private boolean directByBt(int id) {
        Mesh.Link l = mesh.directLink(id);
        return l instanceof SocketLink && !"wifi".equals(((SocketLink) l).transport);
    }

    /** Conecta con todos los que están en mi canal y aún no oigo. */
    int connectAll() {
        int n = 0;
        for (BtTransport.Peer p : reachable()) {
            if (p.connecting || p.channel != channel) continue;
            if (mesh.isDirect(p.nodeId) || inMesh(p.nodeId)) continue;
            connect(p.key); n++;
        }
        return n;
    }

    void disconnect(int id) {
        synchronized (favorites) { favorites.remove(id); }
        saveFavorites();
        for (Mesh.Node node : mesh.roster()) if (node.id == id && node.direct != null) node.direct.close();
    }

    void scan(boolean fast) { bt.scan(fast); bt.loadBonded(); emitState(); }

    private void saveFavorites() {
        Set<String> s = new HashSet<String>();
        synchronized (favorites) { for (int id : favorites) s.add(Integer.toHexString(id)); }
        prefs.edit().putStringSet("favorites", s).apply();
    }

    private boolean inMesh(int id) { for (Mesh.Node n : mesh.roster()) if (n.id == id) return true; return false; }

    private int talkingOnMyChannel() {
        int n = 0;
        synchronized (talkers) { for (Talker t : talkers.values()) if (t.channel == channel) n++; }
        return n;
    }

    // ---------------------------------------------------------------- Mesh.Listener
    @Override
    public void onFrame(byte[] f) {
        int type = Proto.type(f), origin = Proto.origin(f), ch = Proto.channelOf(f);
        if (ch != channel) return;
        switch (type) {
            case Proto.TALK_START: startTalker(origin, ch, Proto.sessionOf(f)); break;
            case Proto.AUDIO: {
                Talker t;
                synchronized (talkers) { t = talkers.get(origin); }
                if (t == null) t = startTalker(origin, ch, Proto.sessionOf(f)); // se perdió el TALK_START
                t.lastAudio = System.currentTimeMillis();
                short[] pcm = new short[Mixer.FRAME];
                Adpcm.decode(f, Proto.audioOffset(), f.length - Proto.audioOffset(), pcm, 0);
                mixer.push(origin, pcm);
                break;
            }
            case Proto.TALK_END: endTalker(origin); break;
            case Proto.CALL: {
                mixer.play(Sfx.call());
                buzz(new long[] { 0, 250, 120, 250, 120, 400 });
                emit("call", obj("id", Integer.toHexString(origin)).put2("name", nameOf(origin)));
                break;
            }
            default: break;
        }
    }

    private Talker startTalker(int origin, int ch, int ses) {
        Talker t; boolean fresh = false;
        synchronized (talkers) {
            t = talkers.get(origin);
            if (t == null) { t = new Talker(); t.id = origin; t.since = System.currentTimeMillis(); talkers.put(origin, t); fresh = true; }
            t.channel = ch; t.session = ses; t.lastAudio = System.currentTimeMillis();
            Mesh.Node n = node(origin);
            if (n != null) { t.name = n.name; t.color = n.color; }
        }
        if (fresh) {
            mixer.play(Sfx.squelchOpen());
            buzz(new long[] { 0, 35 });
            emitRx();
        }
        return t;
    }

    private void endTalker(int origin) {
        Talker t;
        synchronized (talkers) { t = talkers.remove(origin); }
        if (t == null) return;
        mixer.end(origin, roger ? Sfx.roger() : Sfx.squelchOpen());
        emitRx();
    }

    private Mesh.Node node(int id) { for (Mesh.Node n : mesh.roster()) if (n.id == id) return n; return null; }
    private String nameOf(int id) { Mesh.Node n = node(id); return n == null ? "Alguien" : n.name; }

    @Override
    public void onRoster() {
        Set<Integer> now = new HashSet<Integer>();
        for (Mesh.Node n : mesh.roster()) if (n.channel == channel) now.add(n.id);
        boolean joined = false, left = false;
        for (Integer id : now) if (!lastMembers.contains(id)) joined = true;
        for (Integer id : lastMembers) if (!now.contains(id)) left = true;
        lastMembers = now;
        if (joined) { mixer.play(Sfx.join()); buzz(new long[] { 0, 60 }); }
        else if (left) mixer.play(Sfx.leave());
        rosterDirty = true; peersDirty = true;
    }

    // ---------------------------------------------------------------- BtTransport.Callback
    @Override public void onLinkUp(SocketLink l) { mesh.addLink(l); rosterDirty = true; }
    @Override public void onLinkFrame(SocketLink l, byte[] f) { mesh.onReceive(l, f); }
    @Override public void onLinkDown(SocketLink l) { mesh.removeLink(l); rosterDirty = true; peersDirty = true; }
    @Override public void onPeersChanged() { peersDirty = true; }
    @Override public void onTransportError(String msg) { emit("warn", obj("text", msg)); }

    // ---------------------------------------------------------------- temporizadores
    private final Runnable tick = new Runnable() {
        public void run() {
            try { tickOnce(); } catch (Throwable ignored) {}
            main.postDelayed(this, 1000);
        }
    };

    private void tickOnce() {
        long now = System.currentTimeMillis();
        mesh.tick();
        bt.prune(20000);
        wifi.prune(12000);
        // emisores que dejaron de llegar (se perdió el TALK_END o se alejó)
        java.util.List<Integer> gone = new java.util.ArrayList<Integer>();
        synchronized (talkers) { for (Talker t : talkers.values()) if (now - t.lastAudio > 1500) gone.add(t.id); }
        for (Integer id : gone) endTalker(id);
        // límite de tiempo de transmisión, como en las radios de verdad
        if (ptt && now - pttSince > MAX_TX_MS) { ptt(false); emit("warn", obj("text", "Tiempo máximo de transmisión (60 s)")); }
        // reconexión automática con los compañeros y, si se pide, con todo el canal
        List<BtTransport.Peer> cand = reachable();
        for (BtTransport.Peer p : wifi.peers()) if (wifi.failing(p)) { BtTransport.Peer b = blePeer(p.nodeId); if (b != null && !cand.contains(b)) cand.add(b); }
        for (BtTransport.Peer p : cand) {
            if (p.connecting || now - p.seen > 6000) continue;
            boolean isWifi = "wifi".equals(p.transport);
            if (isWifi && wifi.failing(p)) continue; // la Wi-Fi no llega a este compañero: se usa su entrada Bluetooth
            // ya enlazado: solo se rehace si va por Bluetooth y ahora se puede por Wi-Fi
            if (mesh.isDirect(p.nodeId) && !(isWifi && directByBt(p.nodeId))) continue;
            boolean fav; synchronized (favorites) { fav = favorites.contains(p.nodeId); }
            boolean want = fav || mesh.isDirect(p.nodeId) || (autoJoin && p.channel == channel && !inMesh(p.nodeId));
            if (!want) continue;
            Long last = lastAttempt.get(p.key);
            long wait = nodeId < p.nodeId ? 6000 : 11000; // escalonado para no llamarse a la vez
            if (last != null && now - last < wait) continue;
            lastAttempt.put(p.key, now);
            dial(p, true);
        }
        Notifier nt = notifier;
        if (nt != null) {
            int members = 0; for (Mesh.Node n : mesh.roster()) if (n.channel == channel) members++;
            nt.update("Canal " + channel + " · " + (members == 0 ? "esperando compañeros" : members + (members == 1 ? " compañero" : " compañeros")));
        }
    }

    private final Runnable fastTick = new Runnable() {
        public void run() {
            try {
                if (peersDirty) { peersDirty = false; emitPeers(); }
                if (rosterDirty) { rosterDirty = false; emitRoster(); emitState(); }
                emit("level", obj("tx", ptt ? txLevel : 0).put2("rx", audio.rxLevel()));
            } catch (Throwable ignored) {}
            main.postDelayed(this, 90);
        }
    };

    private void buzz(long[] pattern) {
        if (!vibrate) return;
        try {
            Vibrator v = (Vibrator) ctx.getSystemService(Context.VIBRATOR_SERVICE);
            if (v != null && v.hasVibrator()) v.vibrate(VibrationEffect.createWaveform(pattern, -1));
        } catch (Throwable ignored) {}
    }

    // ---------------------------------------------------------------- eventos hacia la interfaz
    void emitAll() { emitState(); emitPeers(); emitRoster(); emitRx(); }

    void emitState() {
        J s = obj("id", Integer.toHexString(nodeId)).put2("name", name).put2("color", color).put2("channel", channel)
                .put2("ptt", ptt).put2("btAvailable", bt.available()).put2("btOn", bt.enabled())
                .put2("advertising", bt.isAdvertising()).put2("scanning", bt.isScanning()).put2("wifi", wifi.active()).put2("links", mesh.linkCount())
                .put2("radioFx", radioFx).put2("roger", roger).put2("autoJoin", autoJoin).put2("vibrate", vibrate)
                .put2("channels", CHANNELS).put2("error", bt.lastError);
        emit("state", s);
    }

    void emitPeers() {
        JSONArray a = new JSONArray();
        long now = System.currentTimeMillis();
        // cada walkie una sola vez: Wi-Fi si funciona, si no BLE; más los emparejados que aún no sabemos quiénes son
        List<BtTransport.Peer> list = new java.util.ArrayList<BtTransport.Peer>();
        Set<Integer> ids = new HashSet<Integer>();
        for (BtTransport.Peer p : wifi.peers()) if (!wifi.failing(p) && ids.add(p.nodeId)) list.add(p);
        for (BtTransport.Peer p : bt.peers()) if ("ble".equals(p.transport) && ids.add(p.nodeId)) list.add(p);
        for (BtTransport.Peer p : bt.peers()) if (!"ble".equals(p.transport) && (p.nodeId == 0 || !ids.contains(p.nodeId))) list.add(p);
        for (BtTransport.Peer p : list) {
            boolean fav; synchronized (favorites) { fav = favorites.contains(p.nodeId); }
            boolean direct = p.nodeId != 0 && mesh.isDirect(p.nodeId);
            a.put(obj("key", p.key).put2("id", Integer.toHexString(p.nodeId)).put2("name", p.name).put2("color", p.color)
                    .put2("channel", p.channel).put2("rssi", p.rssi).put2("bonded", p.bonded).put2("transport", p.transport)
                    .put2("connecting", p.connecting).put2("direct", direct).put2("mesh", p.nodeId != 0 && inMesh(p.nodeId))
                    .put2("fav", fav).put2("ago", p.seen == 0 ? -1 : (now - p.seen) / 1000));
        }
        emit("peers", obj("list", a));
    }

    void emitRoster() {
        JSONArray a = new JSONArray();
        Set<Integer> talking = new HashSet<Integer>();
        synchronized (talkers) { talking.addAll(talkers.keySet()); }
        for (Mesh.Node n : mesh.roster())
            a.put(obj("id", Integer.toHexString(n.id)).put2("name", n.name).put2("color", n.color).put2("channel", n.channel)
                    .put2("direct", n.direct != null).put2("talking", talking.contains(n.id))
                    .put2("via", n.direct instanceof SocketLink ? ((SocketLink) n.direct).transport : ""));
        emit("roster", obj("list", a));
    }

    void emitRx() {
        JSONArray a = new JSONArray();
        synchronized (talkers) {
            for (Talker t : talkers.values())
                a.put(obj("id", Integer.toHexString(t.id)).put2("name", t.name).put2("color", t.color).put2("since", t.since));
        }
        emit("rx", obj("talking", a));
        rosterDirty = true;
    }

    private void emit(String type, JSONObject data) {
        Ui u = ui;
        if (u != null) u.emit(type, data);
    }

    /** JSONObject con put encadenable sin excepciones comprobadas. */
    static final class J extends JSONObject {
        J put2(String k, Object v) { try { put(k, v); } catch (Throwable ignored) {} return this; }
    }
    static J obj(String k, Object v) { return new J().put2(k, v); }
}
