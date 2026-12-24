package com.flavio26.bluetalkie;

import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.InterfaceAddress;
import java.net.NetworkInterface;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Wi-Fi/red local para la versión de PC: mismo protocolo que WifiTransport (Android)
 * — anuncio UDP "BTWF" cada 2 s al puerto 47042 y voz por TCP (47043) con SocketLink —
 * pero sin APIs de Android. Así el PC y los móviles se ven y se oyen en la misma red.
 */
final class DeskWifi implements SocketLink.Owner {
    /** Mismos valores que WifiTransport (Android), que no se compila en el PC. */
    static final int TCP_PORT = 47043, READ_TIMEOUT = 10000;

    interface Callback {
        void onLinkUp(SocketLink l);
        void onLinkFrame(SocketLink l, byte[] f);
        void onLinkDown(SocketLink l);
        void onPeersChanged();
        void onTransportError(String msg);
    }

    static final class Peer {
        String key, name = "", ip, transport = "wifi";
        int nodeId, color, channel, port;
        volatile boolean connecting;
        volatile long seen, ipSeen, failUntil;
    }

    private final Callback cb;
    private final int udpPort;
    private final Map<String, Peer> peers = new HashMap<String, Peer>();
    private final List<SocketLink> links = Collections.synchronizedList(new ArrayList<SocketLink>());
    private volatile boolean running, online;
    private volatile int nodeId, channel, color;
    private volatile String name = "";
    private DatagramSocket udp;
    private ServerSocket server;
    private int generation;
    private boolean warnedBind;
    private final int preferredTcp;

    DeskWifi(Callback cb) { this(cb, WifiBeacon.PORT, TCP_PORT); }

    /** Puertos configurables solo para las pruebas. */
    DeskWifi(Callback cb, int udpPort, int tcpPort) { this.cb = cb; this.udpPort = udpPort; this.preferredTcp = tcpPort; }

    void setProfile(int id, String n, int col, int ch) { nodeId = id; name = n; color = col; channel = ch; }

    boolean active() { return running && online; }

    int tcpPort() { ServerSocket s = server; return s == null ? 0 : s.getLocalPort(); }

    synchronized void start() {
        if (running) return;
        running = true;
        final int gen = ++generation;
        openServer();
        openUdp();
        thread("wifi-accept", new Runnable() { public void run() { acceptLoop(gen); } });
        thread("wifi-listen", new Runnable() { public void run() { listenLoop(gen); } });
        thread("wifi-beacon", new Runnable() { public void run() { beaconLoop(gen); } });
    }

    synchronized void stop() {
        if (!running) return;
        running = false;
        generation++;
        try { if (udp != null) udp.close(); } catch (Throwable ignored) {}
        udp = null;
        try { if (server != null) server.close(); } catch (Throwable ignored) {}
        server = null;
        for (SocketLink l : links()) l.close();
        synchronized (peers) { peers.clear(); }
        online = false;
        cb.onPeersChanged();
    }

    private boolean alive(int gen) { return running && gen == generation; }
    private static Thread thread(String n, Runnable r) { Thread t = new Thread(r, n); t.setDaemon(true); t.start(); return t; }

    private synchronized void openServer() {
        if (server != null) return;
        try {
            ServerSocket s;
            try { s = new ServerSocket(); s.bind(new InetSocketAddress(preferredTcp)); }
            catch (Throwable e) { s = new ServerSocket(); s.bind(new InetSocketAddress(0)); } // otra copia abierta en este PC
            server = s;
        } catch (Throwable e) { server = null; }
    }

    private synchronized void openUdp() {
        if (udp != null) return;
        try {
            DatagramSocket u = new DatagramSocket(null);
            u.setReuseAddress(true);
            u.setBroadcast(true);
            u.bind(new InetSocketAddress(udpPort));
            udp = u;
        } catch (Throwable e) {
            udp = null;
            if (!warnedBind) { warnedBind = true; cb.onTransportError("Wi-Fi: no se pudo abrir el puerto de búsqueda; se reintentará"); }
        }
    }

    // ---------------------------------------------------------------- descubrimiento
    private void beaconLoop(int gen) {
        while (alive(gen)) {
            try {
                if (udp == null) openUdp();
                if (server == null) openServer();
                List<InetAddress> targets = broadcastTargets();
                boolean was = online;
                online = !targets.isEmpty();
                if (online != was) cb.onPeersChanged();
                ServerSocket srv = server; DatagramSocket u = udp;
                if (srv != null && u != null && online) {
                    byte[] b = WifiBeacon.encode(nodeId, srv.getLocalPort(), channel, color, name);
                    for (InetAddress a : targets) {
                        try { u.send(new DatagramPacket(b, b.length, a, udpPort)); } catch (Throwable ignored) {}
                    }
                }
            } catch (Throwable ignored) {}
            try { Thread.sleep(2000); } catch (InterruptedException e) { return; }
        }
    }

    /** Adaptadores que no son una red local de verdad (VPN, máquinas virtuales...). */
    static boolean virtualAdapter(String displayName) {
        String d = displayName == null ? "" : displayName.toLowerCase();
        String[] bad = { "virtual", "vpn", "anyconnect", "hyper-v", "vmware", "virtualbox", "tap-", "wireguard", "tunnel",
                "bluetooth", "loopback", "wsl", "pseudo", "teredo", "fortinet", "globalprotect", "zscaler" };
        for (String b : bad) if (d.contains(b)) return true;
        return false;
    }

    private static boolean usable(NetworkInterface ni) {
        try {
            if (!ni.isUp() || ni.isLoopback() || ni.isPointToPoint() || ni.isVirtual()) return false;
            return !virtualAdapter(ni.getDisplayName()) && !virtualAdapter(ni.getName());
        } catch (Throwable e) { return false; }
    }

    /** Broadcast de cada red local activa (Wi-Fi o cable) más 255.255.255.255. */
    static List<InetAddress> broadcastTargets() {
        Set<InetAddress> out = new LinkedHashSet<InetAddress>();
        List<NetworkInterface> all;
        try { all = Collections.list(NetworkInterface.getNetworkInterfaces()); } catch (Throwable e) { return new ArrayList<InetAddress>(); }
        for (NetworkInterface ni : all) {
            try {
                if (!usable(ni)) continue;
                for (InterfaceAddress ia : ni.getInterfaceAddresses()) {
                    if (!(ia.getAddress() instanceof Inet4Address) || ia.getBroadcast() == null) continue;
                    if (ia.getAddress().isLinkLocalAddress()) continue; // 169.254.x.x: sin red de verdad
                    out.add(ia.getBroadcast());
                }
            } catch (Throwable ignored) {}
        }
        if (!out.isEmpty()) { try { out.add(InetAddress.getByName("255.255.255.255")); } catch (Throwable ignored) {} }
        return new ArrayList<InetAddress>(out);
    }

    static boolean sameSubnet(String ip) {
        try {
            byte[] t = InetAddress.getByName(ip).getAddress();
            if (t.length != 4) return false;
            for (NetworkInterface ni : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                try {
                    if (!ni.isUp()) continue;
                    for (InterfaceAddress ia : ni.getInterfaceAddresses()) {
                        if (!(ia.getAddress() instanceof Inet4Address)) continue;
                        if (Subnet.contains(ia.getAddress().getAddress(), ia.getNetworkPrefixLength(), t)) return true;
                    }
                } catch (Throwable ignored) {}
            }
        } catch (Throwable ignored) {}
        return false;
    }

    private void listenLoop(int gen) {
        byte[] buf = new byte[256];
        while (alive(gen)) {
            DatagramSocket u = udp;
            if (u == null) { try { Thread.sleep(500); } catch (InterruptedException e) { return; } continue; }
            try {
                DatagramPacket p = new DatagramPacket(buf, buf.length);
                u.receive(p);
                WifiBeacon w = WifiBeacon.decode(p.getData(), p.getLength());
                if (w == null || w.nodeId == nodeId) continue;
                onBeacon(w, p.getAddress().getHostAddress());
            } catch (Throwable e) {
                if (!alive(gen)) return;
                try { Thread.sleep(300); } catch (InterruptedException ie) { return; }
            }
        }
    }

    void onBeacon(WifiBeacon w, String ip) {
        String key = "wifi:" + Integer.toHexString(w.nodeId);
        long now = System.currentTimeMillis();
        boolean changed;
        synchronized (peers) {
            Peer peer = peers.get(key);
            if (peer == null) { peer = new Peer(); peer.key = key; peers.put(key, peer); changed = true; }
            else changed = peer.channel != w.channel || peer.color != w.color || !w.name.equals(peer.name);
            if (!ip.equals(peer.ip)) {
                boolean keepOld = peer.ip != null && now - peer.ipSeen < 6000 && (!sameSubnet(ip) || sameSubnet(peer.ip));
                if (!keepOld) { peer.ip = ip; changed = true; }
            }
            if (ip.equals(peer.ip)) peer.ipSeen = now;
            if (peer.port != w.tcpPort) changed = true;
            peer.nodeId = w.nodeId; peer.name = w.name; peer.color = w.color; peer.channel = w.channel;
            peer.port = w.tcpPort; peer.seen = now;
        }
        if (changed) cb.onPeersChanged();
    }

    List<Peer> peers() { synchronized (peers) { return new ArrayList<Peer>(peers.values()); } }
    Peer peer(String key) { synchronized (peers) { return peers.get(key); } }

    void prune(long maxAge) {
        long now = System.currentTimeMillis(); boolean changed = false;
        synchronized (peers) {
            for (java.util.Iterator<Peer> it = peers.values().iterator(); it.hasNext(); ) {
                Peer p = it.next();
                if (!p.connecting && now - p.seen > maxAge) { it.remove(); changed = true; }
            }
        }
        if (changed) cb.onPeersChanged();
    }

    // ---------------------------------------------------------------- enlaces TCP
    private void acceptLoop(int gen) {
        while (alive(gen)) {
            ServerSocket srv = server;
            if (srv == null) { try { Thread.sleep(500); } catch (InterruptedException e) { return; } continue; }
            try { attach(srv.accept(), false); }
            catch (Throwable e) {
                if (!alive(gen)) return;
                try { Thread.sleep(300); } catch (InterruptedException ie) { return; }
            }
        }
    }

    private void attach(Socket s, boolean outgoing) {
        if (!running) { try { s.close(); } catch (Throwable ignored) {} return; }
        try {
            s.setTcpNoDelay(true);
            s.setKeepAlive(true);
            s.setSoTimeout(READ_TIMEOUT);
            try { s.setTrafficClass(0xB8); } catch (Throwable ignored) {}
            SocketLink l = new SocketLink(s.getInputStream(), s.getOutputStream(), s,
                    s.getInetAddress().getHostAddress(), outgoing, "wifi", this);
            links.add(l);
            l.start();
            cb.onLinkUp(l);
        } catch (Throwable e) { try { s.close(); } catch (Throwable ignored) {} }
    }

    void connect(String key, final boolean quiet) {
        final Peer p;
        synchronized (peers) {
            p = peers.get(key);
            if (p == null || p.connecting || p.ip == null || !running) return;
            p.connecting = true;
        }
        cb.onPeersChanged();
        final String ip = p.ip; final int port = p.port;
        thread("wifi-connect", new Runnable() { public void run() {
            Socket s = new Socket();
            try {
                s.connect(new InetSocketAddress(ip, port), 5000);
                p.failUntil = 0;
                attach(s, true);
            } catch (Throwable e) {
                try { s.close(); } catch (Throwable ignored) {}
                p.failUntil = System.currentTimeMillis() + 20000; // en el PC no hay Bluetooth de respaldo: reintento antes
                if (!quiet) cb.onTransportError("No se pudo conectar con " + (p.name.isEmpty() ? "el walkie" : p.name)
                        + " por la red. Revisa el cortafuegos de Windows o que el router no aísle los dispositivos");
            } finally { synchronized (peers) { p.connecting = false; } cb.onPeersChanged(); }
        } });
    }

    boolean failing(Peer p) { return p != null && System.currentTimeMillis() < p.failUntil; }

    @Override public void onFrame(SocketLink l, byte[] f) { cb.onLinkFrame(l, f); }
    @Override public void onClosed(SocketLink l) { links.remove(l); cb.onLinkDown(l); }

    List<SocketLink> links() { synchronized (links) { return new ArrayList<SocketLink>(links); } }
}
