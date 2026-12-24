package com.flavio26.bluetalkie;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Red en malla sobre enlaces punto a punto (Bluetooth). Cada nodo reenvía lo que oye a sus
 * otros enlaces, con deduplicación (origen,seq) y TTL, así todos se oyen aunque no estén
 * conectados directamente entre sí. Lógica pura, sin Android: se prueba en el JDK.
 */
public final class Mesh {

    public interface Link {
        /** Encola sin bloquear; droppable = puede descartarse si el enlace va atascado (audio). */
        void send(byte[] frame, boolean droppable);
        void close();
        /** true si este extremo inició la conexión. */
        boolean outgoing();
        /** Prioridad del enlace (Wi-Fi 1, Bluetooth 0): con dos enlaces al mismo nodo se queda el de más prioridad. */
        default int priority() { return 0; }
    }

    public interface Listener {
        void onRoster();
        /** TALK_START, AUDIO, TALK_END o CALL de otro nodo (de cualquier canal). */
        void onFrame(byte[] f);
    }

    public interface Clock { long now(); }

    public static final class Node {
        public final int id;
        public String name = ""; public int color, channel;
        public long lastSeen;
        public Link direct;
        Node(int id) { this.id = id; }
    }

    public static final long PRESENCE_EVERY = 2500, EXPIRE = 9000;

    private final int self;
    private final Clock clock;
    private Listener listener;
    private int channel = 1, color = 0;
    private String name = "";
    private int seq = 1;
    private long lastPresence;
    private final List<Link> links = new ArrayList<Link>();
    private final Map<Link, Integer> linkNode = new HashMap<Link, Integer>();
    private final Map<Integer, Node> nodes = new LinkedHashMap<Integer, Node>();
    private final LinkedHashMap<Long, Boolean> seen = new LinkedHashMap<Long, Boolean>(4096, 0.75f, false) {
        protected boolean removeEldestEntry(Map.Entry<Long, Boolean> e) { return size() > 4096; }
    };

    public Mesh(int selfId, Clock clock) { this.self = selfId; this.clock = clock; }

    public int self() { return self; }
    public void setListener(Listener l) { listener = l; }

    public synchronized void setProfile(String name, int color, int channel) {
        this.name = name == null ? "" : name; this.color = color; this.channel = channel;
        lastPresence = 0; // anunciar enseguida
    }

    public synchronized int nextSeq() { return seq++; }

    /** Enlace recién abierto: saludamos con nuestro perfil. */
    public void addLink(Link l) {
        byte[] hello;
        synchronized (this) {
            links.add(l);
            byte[] p = Proto.profile(channel, color, name);
            hello = Proto.frame(Proto.HELLO, self, nextSeq(), p, 0, p.length);
        }
        l.send(hello, false);
    }

    public void removeLink(Link l) {
        boolean changed;
        synchronized (this) {
            changed = links.remove(l);
            Integer id = linkNode.remove(l);
            if (id != null) {
                Node n = nodes.get(id);
                if (n != null && n.direct == l) { n.direct = null; n.lastSeen = clock.now() - EXPIRE + 3000; }
            }
        }
        if (changed) fireRoster();
    }

    public synchronized int linkCount() { return links.size(); }

    public synchronized List<Node> roster() { return new ArrayList<Node>(nodes.values()); }

    /** Enlace directo con un nodo (o null). */
    public synchronized Link directLink(int id) { Node n = nodes.get(id); return n == null ? null : n.direct; }

    public synchronized boolean isDirect(int id) { Node n = nodes.get(id); return n != null && n.direct != null; }

    /** Paquete recibido por un enlace. */
    public void onReceive(Link from, byte[] f) {
        if (f == null || f.length < Proto.HEADER) return;
        int type = Proto.type(f), origin = Proto.origin(f);
        boolean roster = false, deliver = false;
        List<Link> forward = null;
        Link closeIt = null;
        synchronized (this) {
            if (!links.contains(from)) return;
            if (type == Proto.HELLO) {
                if (origin == self) { closeIt = from; } // nos conectamos a nosotros mismos
                else {
                    Node n = node(origin);
                    if (n.direct != null && n.direct != from) {
                        // conexión duplicada (ambos se llamaron a la vez): misma regla en ambos lados
                        int pn = from.priority(), po = n.direct.priority();
                        boolean keepNew = pn != po ? pn > po : from.outgoing() == (self < origin);
                        Link drop = keepNew ? n.direct : from;
                        if (keepNew) { linkNode.remove(n.direct); n.direct = from; linkNode.put(from, origin); }
                        closeIt = drop;
                    } else { n.direct = from; linkNode.put(from, origin); }
                    applyProfile(n, f);
                    roster = true;
                }
            } else {
                long key = ((long) origin << 32) | (Proto.seq(f) & 0xFFFFFFFFL);
                if (origin == self || seen.containsKey(key)) return;
                seen.put(key, Boolean.TRUE);
                if (type == Proto.PRESENCE) { applyProfile(node(origin), f); roster = true; }
                else if (type == Proto.BYE) { Node n = nodes.get(origin); if (n != null && n.direct == null) { nodes.remove(origin); roster = true; } }
                else { Node n = nodes.get(origin); if (n != null) n.lastSeen = clock.now(); deliver = true; }
                if (Proto.ttl(f) > 1 && links.size() > 1) {
                    forward = new ArrayList<Link>(links);
                    forward.remove(from);
                }
            }
        }
        if (closeIt != null) closeIt.close();
        if (forward != null) {
            byte[] copy = f.clone();
            copy[1] = (byte) (Proto.ttl(f) - 1);
            boolean drop = type == Proto.AUDIO;
            for (Link l : forward) l.send(copy, drop);
        }
        if (deliver && listener != null) listener.onFrame(f);
        if (roster) fireRoster();
    }

    /** Envía un paquete propio a todos los enlaces. */
    public void broadcast(byte[] f) {
        List<Link> to;
        synchronized (this) {
            seen.put(((long) self << 32) | (Proto.seq(f) & 0xFFFFFFFFL), Boolean.TRUE);
            to = new ArrayList<Link>(links);
        }
        boolean drop = Proto.type(f) == Proto.AUDIO;
        for (Link l : to) l.send(f, drop);
    }

    /** Llamar periódicamente (~1 s): anuncia presencia y caduca nodos que ya no se oyen. */
    public void tick() {
        long now = clock.now();
        byte[] presence = null;
        boolean roster = false;
        synchronized (this) {
            if (now - lastPresence >= PRESENCE_EVERY && !links.isEmpty()) {
                lastPresence = now;
                byte[] p = Proto.profile(channel, color, name);
                presence = Proto.frame(Proto.PRESENCE, self, nextSeq(), p, 0, p.length);
            }
            java.util.Iterator<Node> it = nodes.values().iterator();
            while (it.hasNext()) {
                Node n = it.next();
                if (n.direct == null && now - n.lastSeen > EXPIRE) { it.remove(); roster = true; }
                else if (n.direct != null) n.lastSeen = Math.max(n.lastSeen, now - 1000);
            }
        }
        if (presence != null) broadcast(presence);
        if (roster) fireRoster();
    }

    /** Despedida ordenada antes de cerrar la app. */
    public void bye() {
        broadcast(Proto.frame(Proto.BYE, self, nextSeq(), new byte[0], 0, 0));
    }

    private Node node(int id) {
        Node n = nodes.get(id);
        if (n == null) { n = new Node(id); nodes.put(id, n); }
        return n;
    }

    private void applyProfile(Node n, byte[] f) {
        Proto.Profile p = Proto.readProfile(f);
        if (p != null) { n.name = p.name; n.color = p.color; n.channel = p.channel; }
        n.lastSeen = clock.now();
    }

    private void fireRoster() { if (listener != null) listener.onRoster(); }
}
