package com.flavio26.bluetalkie;

import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

/** El walkie de PC: igual que Radio (Android) pero solo por la red local (DeskWifi), con audio javax.sound. */
final class DeskRadio implements DeskWifi.Callback, Mesh.Listener, DeskAudio.Errors {

    interface Ui { void emit(String type, Json data); }

    static final int CHANNELS = 16, MAX_TX_MS = 60000, VOL_MAX = 15;

    private final DeskPrefs prefs;
    final Mesh mesh;
    final Mixer mixer = new Mixer();
    final DeskAudio audio;
    final DeskWifi wifi;
    private volatile Ui ui;

    private final int nodeId;
    private String name;
    private int color, channel, volume;
    private boolean radioFx, roger, autoJoin;
    private final Set<Integer> favorites = new HashSet<Integer>();
    private final Map<String, Long> lastAttempt = new ConcurrentHashMap<String, Long>();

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
    private volatile boolean peersDirty, rosterDirty;
    private final ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "radio-timer"); t.setDaemon(true); return t;
    });
    private ScheduledFuture<?> tickF, fastF;

    /** udpPort/tcpPort a 0 = los de siempre (47042/47043); otros valores solo en pruebas. */
    DeskRadio(DeskPrefs prefs, int udpPort, int tcpPort) {
        this.prefs = prefs;
        int id = prefs.getInt("nodeId", 0);
        if (id == 0) { id = new SecureRandom().nextInt() | 1; prefs.put("nodeId", id).save(); }
        nodeId = id;
        name = prefs.get("name", "PC-" + Integer.toHexString(id & 0xFFFF).toUpperCase());
        color = prefs.getInt("color", 4);
        channel = clampCh(prefs.getInt("channel", 1));
        radioFx = prefs.getBool("radioFx", true);
        roger = prefs.getBool("roger", true);
        autoJoin = prefs.getBool("autoJoin", true); // en el PC no hay coste de batería: unirse solo al canal
        volume = Math.max(0, Math.min(VOL_MAX, prefs.getInt("volume", 10)));
        for (String s : prefs.get("favorites", "").split(",")) {
            try { if (!s.isEmpty()) favorites.add((int) Long.parseLong(s, 16)); } catch (Throwable ignored) {}
        }
        mesh = new Mesh(nodeId, System::currentTimeMillis);
        mesh.setListener(this);
        mesh.setProfile(name, color, channel);
        mixer.setRadio(radioFx);
        mixer.setVolume(volume / 10f);
        audio = new DeskAudio(mixer, this);
        wifi = udpPort == 0 ? new DeskWifi(this) : new DeskWifi(this, udpPort, tcpPort);
        wifi.setProfile(nodeId, name, color, channel);
    }

    static int clampCh(int c) { return c < 1 ? 1 : c > CHANNELS ? CHANNELS : c; }
    int nodeId() { return nodeId; }

    void setUi(Ui u) { ui = u; }

    synchronized void start() {
        if (started) return;
        started = true;
        audio.startPlayback();
        wifi.start();
        tickF = timer.scheduleWithFixedDelay(() -> { try { tickOnce(); } catch (Throwable ignored) {} }, 0, 1000, TimeUnit.MILLISECONDS);
        fastF = timer.scheduleWithFixedDelay(this::fastTick, 90, 90, TimeUnit.MILLISECONDS);
        emitState();
    }

    synchronized void shutdown() {
        if (!started) return;
        if (ptt) ptt(false);
        try { mesh.bye(); } catch (Throwable ignored) {}
        try { Thread.sleep(150); } catch (InterruptedException ignored) {} // que la despedida salga antes de cerrar
        wifi.stop();
        audio.stopPlayback();
        if (tickF != null) tickF.cancel(false);
        if (fastF != null) fastF.cancel(false);
        started = false;
    }

    // ---------------------------------------------------------------- acciones de la interfaz
    synchronized void setProfile(String n, int col, int ch) {
        n = n == null ? "" : n.trim();
        if (n.length() == 0) n = name;
        if (n.length() > 20) n = n.substring(0, 20);
        boolean chChanged = clampCh(ch) != channel;
        name = n; color = Math.max(0, Math.min(15, col)); channel = clampCh(ch);
        prefs.put("name", name).put("color", color).put("channel", channel).save();
        mesh.setProfile(name, color, channel);
        wifi.setProfile(nodeId, name, color, channel);
        if (chChanged) {
            synchronized (talkers) { for (Integer id : talkers.keySet()) mixer.end(id); talkers.clear(); }
            emitRx();
        }
        rosterDirty = true;
        emitState();
    }

    synchronized void setOptions(boolean fx, boolean rog, boolean auto) {
        radioFx = fx; roger = rog; autoJoin = auto;
        mixer.setRadio(fx);
        prefs.put("radioFx", fx).put("roger", rog).put("autoJoin", auto).save();
        emitState();
    }

    void setVolume(int v) {
        volume = Math.max(0, Math.min(VOL_MAX, v));
        mixer.setVolume(volume / 10f);
        prefs.put("volume", volume).save();
        emitVolume();
    }

    void emitVolume() { emit("volume", Json.obj("v", volume).put2("max", VOL_MAX)); }

    synchronized void ptt(boolean down) {
        if (down == ptt) return;
        if (down) {
            ptt = true; pttSince = System.currentTimeMillis();
            session = (session + 1) & 0xFFFF;
            enc = new Adpcm.State(); audioIndex = 0;
            mixer.setMuted(true);
            mixer.play(Sfx.txStart());
            mesh.broadcast(Proto.control(Proto.TALK_START, nodeId, mesh.nextSeq(), channel, session));
            audio.startMic(this::sendVoice);
            if (talkingOnMyChannel() > 0) emit("warn", Json.obj("text", "Canal ocupado: estáis hablando a la vez"));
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

    void sendVoice(short[] pcm, int level) {
        int n, idx, ch, ses;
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
        DeskWifi.Peer p = wifi.peer(key);
        if (p == null) return;
        if (p.nodeId != 0) { synchronized (favorites) { favorites.add(p.nodeId); } saveFavorites(); }
        lastAttempt.put(p.key, System.currentTimeMillis());
        wifi.connect(p.key, false);
    }

    int connectAll() {
        int n = 0;
        for (DeskWifi.Peer p : wifi.peers()) {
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

    private void saveFavorites() {
        StringBuilder b = new StringBuilder();
        synchronized (favorites) { for (int id : favorites) { if (b.length() > 0) b.append(','); b.append(Integer.toHexString(id)); } }
        prefs.put("favorites", b).save();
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
                if (t == null) t = startTalker(origin, ch, Proto.sessionOf(f));
                t.lastAudio = System.currentTimeMillis();
                short[] pcm = new short[Mixer.FRAME];
                Adpcm.decode(f, Proto.audioOffset(), f.length - Proto.audioOffset(), pcm, 0);
                mixer.push(origin, pcm);
                break;
            }
            case Proto.TALK_END: endTalker(origin); break;
            case Proto.CALL: {
                mixer.play(Sfx.call());
                emit("call", Json.obj("id", Integer.toHexString(origin)).put2("name", nameOf(origin)));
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
        if (fresh) { mixer.play(Sfx.squelchOpen()); emitRx(); }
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
        if (joined) mixer.play(Sfx.join());
        else if (left) mixer.play(Sfx.leave());
        rosterDirty = true; peersDirty = true;
    }

    // ---------------------------------------------------------------- DeskWifi.Callback
    @Override public void onLinkUp(SocketLink l) { mesh.addLink(l); rosterDirty = true; }
    @Override public void onLinkFrame(SocketLink l, byte[] f) { mesh.onReceive(l, f); }
    @Override public void onLinkDown(SocketLink l) { mesh.removeLink(l); rosterDirty = true; peersDirty = true; }
    @Override public void onPeersChanged() { peersDirty = true; }
    @Override public void onTransportError(String msg) { emit("warn", Json.obj("text", msg)); }
    @Override public void onAudioError(String msg) { emit("warn", Json.obj("text", msg)); }

    // ---------------------------------------------------------------- temporizadores
    void tickOnce() {
        long now = System.currentTimeMillis();
        mesh.tick();
        wifi.prune(12000);
        List<Integer> gone = new ArrayList<Integer>();
        synchronized (talkers) { for (Talker t : talkers.values()) if (now - t.lastAudio > 1500) gone.add(t.id); }
        for (Integer id : gone) endTalker(id);
        if (ptt && now - pttSince > MAX_TX_MS) { ptt(false); emit("warn", Json.obj("text", "Tiempo máximo de transmisión (60 s)")); }
        for (DeskWifi.Peer p : wifi.peers()) {
            if (p.connecting || now - p.seen > 6000 || wifi.failing(p)) continue;
            if (mesh.isDirect(p.nodeId)) continue;
            boolean fav; synchronized (favorites) { fav = favorites.contains(p.nodeId); }
            boolean want = fav || (autoJoin && p.channel == channel && !inMesh(p.nodeId));
            if (!want) continue;
            Long last = lastAttempt.get(p.key);
            long wait = nodeId < p.nodeId ? 6000 : 11000;
            if (last != null && now - last < wait) continue;
            lastAttempt.put(p.key, now);
            wifi.connect(p.key, true);
        }
    }

    private void fastTick() {
        try {
            if (peersDirty) { peersDirty = false; emitPeers(); }
            if (rosterDirty) { rosterDirty = false; emitRoster(); emitState(); }
            emit("level", Json.obj("tx", ptt ? txLevel : 0).put2("rx", audio.rxLevel()));
        } catch (Throwable ignored) {}
    }

    // ---------------------------------------------------------------- eventos hacia la interfaz
    void emitAll() { emitState(); emitPeers(); emitRoster(); emitRx(); emitVolume(); }

    void emitState() {
        Json s = Json.obj("id", Integer.toHexString(nodeId)).put2("name", name).put2("color", color).put2("channel", channel)
                .put2("ptt", ptt).put2("btAvailable", false).put2("btOn", false).put2("desktop", true)
                .put2("advertising", false).put2("scanning", false).put2("wifi", wifi.active()).put2("links", mesh.linkCount())
                .put2("radioFx", radioFx).put2("roger", roger).put2("autoJoin", autoJoin).put2("vibrate", false)
                .put2("channels", CHANNELS).put2("error", "");
        emit("state", s);
    }

    void emitPeers() {
        List<Object> a = Json.arr();
        long now = System.currentTimeMillis();
        for (DeskWifi.Peer p : wifi.peers()) {
            boolean fav; synchronized (favorites) { fav = favorites.contains(p.nodeId); }
            boolean direct = p.nodeId != 0 && mesh.isDirect(p.nodeId);
            a.add(Json.obj("key", p.key).put2("id", Integer.toHexString(p.nodeId)).put2("name", p.name).put2("color", p.color)
                    .put2("channel", p.channel).put2("rssi", 0).put2("bonded", false).put2("transport", "wifi")
                    .put2("connecting", p.connecting).put2("direct", direct).put2("mesh", p.nodeId != 0 && inMesh(p.nodeId))
                    .put2("fav", fav).put2("ago", p.seen == 0 ? -1 : (now - p.seen) / 1000));
        }
        emit("peers", Json.obj("list", a));
    }

    void emitRoster() {
        List<Object> a = Json.arr();
        Set<Integer> talking = new HashSet<Integer>();
        synchronized (talkers) { talking.addAll(talkers.keySet()); }
        for (Mesh.Node n : mesh.roster())
            a.add(Json.obj("id", Integer.toHexString(n.id)).put2("name", n.name).put2("color", n.color).put2("channel", n.channel)
                    .put2("direct", n.direct != null).put2("talking", talking.contains(n.id))
                    .put2("via", n.direct instanceof SocketLink ? ((SocketLink) n.direct).transport : ""));
        emit("roster", Json.obj("list", a));
    }

    void emitRx() {
        List<Object> a = Json.arr();
        synchronized (talkers) {
            for (Talker t : talkers.values())
                a.add(Json.obj("id", Integer.toHexString(t.id)).put2("name", t.name).put2("color", t.color).put2("since", t.since));
        }
        emit("rx", Json.obj("talking", a));
        rosterDirty = true;
    }

    private void emit(String type, Json data) {
        Ui u = ui;
        if (u != null) u.emit(type, data);
    }
}
