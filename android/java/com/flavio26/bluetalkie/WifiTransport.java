package com.flavio26.bluetalkie;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.net.wifi.WifiManager;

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
 * Walkies en la misma red Wi-Fi (router o zona Wi-Fi de un móvil), sin Internet:
 * anuncio UDP por broadcast cada 2 s para encontrarse y TCP para la voz.
 * Entrega los enlaces a la misma malla que el Bluetooth.
 *
 * Si la Wi-Fi no tiene Internet y hay datos móviles, Android saca por los datos los sockets
 * "sueltos"; por eso el envío de anuncios y las conexiones salientes se atan a la red Wi-Fi.
 */
final class WifiTransport implements SocketLink.Owner {
    static final int TCP_PORT = 47043;
    /** Sin ningún paquete en este tiempo el enlace TCP se da por muerto (la presencia llega cada 2,5 s). */
    static final int READ_TIMEOUT = 10000;

    private final Context ctx;
    private final BtTransport.Callback cb;
    private final Map<String, BtTransport.Peer> peers = new HashMap<String, BtTransport.Peer>();
    private final List<SocketLink> links = Collections.synchronizedList(new ArrayList<SocketLink>());
    private volatile boolean running;
    private volatile int nodeId, channel, color;
    private volatile String name = "";
    private volatile boolean online;
    private volatile Network wifiNet;
    private ConnectivityManager.NetworkCallback netCb;
    private DatagramSocket udp;        // recibe anuncios (sin atar: escucha en todas las interfaces)
    private DatagramSocket txWifi;     // envía anuncios por la red Wi-Fi aunque la red por defecto sean los datos
    private Network txNet;
    private ServerSocket server;
    private WifiManager.MulticastLock lock;
    private int generation;
    private boolean warnedBind;

    WifiTransport(Context ctx, BtTransport.Callback cb) { this.ctx = ctx.getApplicationContext(); this.cb = cb; }

    void setProfile(int id, String n, int col, int ch) { nodeId = id; name = n; color = col; channel = ch; }

    /** ¿Hay una red local (Wi-Fi o zona Wi-Fi) donde buscar compañeros? */
    boolean active() { return running && online; }

    synchronized void start() {
        if (running) return;
        running = true;
        final int gen = ++generation;
        try {
            WifiManager wm = (WifiManager) ctx.getSystemService(Context.WIFI_SERVICE);
            if (wm != null) { lock = wm.createMulticastLock("bluetalkie"); lock.setReferenceCounted(false); lock.acquire(); }
        } catch (Throwable ignored) {}
        watchWifi();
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
        close(udp); udp = null;
        close(txWifi); txWifi = null; txNet = null;
        try { if (server != null) server.close(); } catch (Throwable ignored) {}
        server = null;
        for (SocketLink l : links()) l.close();
        try { if (lock != null && lock.isHeld()) lock.release(); } catch (Throwable ignored) {}
        try {
            if (netCb != null) ((ConnectivityManager) ctx.getSystemService(Context.CONNECTIVITY_SERVICE)).unregisterNetworkCallback(netCb);
        } catch (Throwable ignored) {}
        netCb = null; wifiNet = null;
        synchronized (peers) { peers.clear(); }
        online = false;
        cb.onPeersChanged();
    }

    private boolean alive(int gen) { return running && gen == generation; }
    private static void close(DatagramSocket s) { try { if (s != null) s.close(); } catch (Throwable ignored) {} }
    private Thread thread(String n, Runnable r) { Thread t = new Thread(r, n); t.setDaemon(true); t.start(); return t; }

    /** Sigue la red Wi-Fi (aunque no tenga Internet) para atar a ella los sockets. */
    private void watchWifi() {
        try {
            ConnectivityManager cm = (ConnectivityManager) ctx.getSystemService(Context.CONNECTIVITY_SERVICE);
            netCb = new ConnectivityManager.NetworkCallback() {
                @Override public void onAvailable(Network n) { wifiNet = n; }
                @Override public void onLost(Network n) { if (n.equals(wifiNet)) wifiNet = null; }
            };
            cm.registerNetworkCallback(new NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI).build(), netCb);
        } catch (Throwable ignored) {}
    }

    private synchronized void openServer() {
        if (server != null) return;
        try {
            ServerSocket s = new ServerSocket();
            s.setReuseAddress(true);
            try { s.bind(new InetSocketAddress(TCP_PORT)); }
            catch (Throwable e) { // puerto ocupado: Java ya cerró el socket, hay que crear otro
                try { s.close(); } catch (Throwable ignored) {}
                s = new ServerSocket(); s.setReuseAddress(true); s.bind(new InetSocketAddress(0));
            }
            server = s;
        } catch (Throwable e) { server = null; }
    }

    private synchronized void openUdp() {
        if (udp != null) return;
        try {
            DatagramSocket u = new DatagramSocket(null);
            u.setReuseAddress(true);
            u.setBroadcast(true);
            u.bind(new InetSocketAddress(WifiBeacon.PORT));
            udp = u;
        } catch (Throwable e) {
            udp = null;
            if (!warnedBind) { warnedBind = true; cb.onTransportError("Wi-Fi: no se pudo abrir el puerto de búsqueda; se reintentará"); }
        }
    }

    /** Socket de envío atado a la red Wi-Fi actual (se rehace si la red cambia). */
    private synchronized DatagramSocket txSocket() {
        Network n = wifiNet;
        if (n == null) { close(txWifi); txWifi = null; txNet = null; return null; }
        if (txWifi != null && n.equals(txNet)) return txWifi;
        close(txWifi); txWifi = null; txNet = null;
        try {
            DatagramSocket s = new DatagramSocket();
            s.setBroadcast(true);
            n.bindSocket(s);
            txWifi = s; txNet = n;
        } catch (Throwable ignored) {}
        return txWifi;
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
                ServerSocket srv = server;
                if (srv != null && online) {
                    byte[] b = WifiBeacon.encode(nodeId, srv.getLocalPort(), channel, color, name);
                    DatagramSocket tx = txSocket(), plain = udp;
                    for (InetAddress a : targets) {
                        DatagramPacket pk = new DatagramPacket(b, b.length, a, WifiBeacon.PORT);
                        // atado a la Wi-Fi (clientes de una zona Wi-Fi con datos activos) y suelto (quien comparte la zona Wi-Fi)
                        if (tx != null) { try { tx.send(pk); } catch (Throwable ignored) {} }
                        if (plain != null) { try { plain.send(pk); } catch (Throwable ignored) {} }
                    }
                }
            } catch (Throwable ignored) {}
            try { Thread.sleep(2000); } catch (InterruptedException e) { return; }
        }
    }

    /** Direcciones de broadcast de las redes locales activas (Wi-Fi, zona Wi-Fi, Ethernet...). Sin datos móviles. */
    static List<InetAddress> broadcastTargets() {
        Set<InetAddress> out = new LinkedHashSet<InetAddress>();
        List<NetworkInterface> all;
        try { all = Collections.list(NetworkInterface.getNetworkInterfaces()); } catch (Throwable e) { return new ArrayList<InetAddress>(); }
        for (NetworkInterface ni : all) {
            try { // una interfaz que cambia en este momento no debe tumbar a las demás
                if (!ni.isUp() || ni.isLoopback() || ni.isPointToPoint()) continue;
                if (!localName(ni.getName())) continue;
                for (InterfaceAddress ia : ni.getInterfaceAddresses()) {
                    if (ia.getAddress() instanceof Inet4Address && ia.getBroadcast() != null) out.add(ia.getBroadcast());
                }
            } catch (Throwable ignored) {}
        }
        if (!out.isEmpty()) { try { out.add(InetAddress.getByName("255.255.255.255")); } catch (Throwable ignored) {} }
        return new ArrayList<InetAddress>(out);
    }

    static boolean localName(String name) {
        String n = name == null ? "" : name.toLowerCase();
        return !(n.startsWith("rmnet") || n.startsWith("ccmni") || n.startsWith("tun") || n.startsWith("dummy") || n.startsWith("p2p"));
    }

    /** ¿Está esta IP en la misma subred que alguna de nuestras interfaces locales? */
    static boolean sameSubnet(String ip) {
        try {
            byte[] t = InetAddress.getByName(ip).getAddress();
            if (t.length != 4) return false;
            for (NetworkInterface ni : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                try {
                    if (!ni.isUp() || !localName(ni.getName())) continue;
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
                String key = "wifi:" + Integer.toHexString(w.nodeId);
                String ip = p.getAddress().getHostAddress();
                long now = System.currentTimeMillis();
                boolean changed;
                synchronized (peers) {
                    BtTransport.Peer peer = peers.get(key);
                    if (peer == null) { peer = new BtTransport.Peer(); peer.key = key; peer.transport = "wifi"; peers.put(key, peer); changed = true; }
                    else changed = peer.channel != w.channel || peer.color != w.color || !w.name.equals(peer.name);
                    // un móvil con dos redes anuncia desde dos IP: nos quedamos con la de nuestra subred y no saltamos de una a otra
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
            } catch (Throwable e) {
                if (!alive(gen)) return;
                try { Thread.sleep(300); } catch (InterruptedException ie) { return; }
            }
        }
    }

    List<BtTransport.Peer> peers() { synchronized (peers) { return new ArrayList<BtTransport.Peer>(peers.values()); } }
    BtTransport.Peer peer(String key) { synchronized (peers) { return peers.get(key); } }

    void prune(long maxAge) {
        long now = System.currentTimeMillis(); boolean changed = false;
        synchronized (peers) {
            for (java.util.Iterator<BtTransport.Peer> it = peers.values().iterator(); it.hasNext(); ) {
                BtTransport.Peer p = it.next();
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
            try {
                Socket s = srv.accept();
                attach(s, false);
            } catch (Throwable e) {
                if (!alive(gen)) return;
                try { Thread.sleep(300); } catch (InterruptedException ie) { return; }
            }
        }
    }

    private void attach(Socket s, boolean outgoing) {
        if (!running) { try { s.close(); } catch (Throwable ignored) {} return; } // se apagó mientras conectaba
        try {
            s.setTcpNoDelay(true);
            s.setKeepAlive(true);
            s.setSoTimeout(READ_TIMEOUT);
            try { s.setTrafficClass(0xB8); } catch (Throwable ignored) {} // EF: voz
            SocketLink l = new SocketLink(s.getInputStream(), s.getOutputStream(), s,
                    s.getInetAddress().getHostAddress(), outgoing, "wifi", this);
            links.add(l);
            l.start();
            cb.onLinkUp(l);
        } catch (Throwable e) { try { s.close(); } catch (Throwable ignored) {} }
    }

    void connect(String key) { connect(key, false); }

    /** quiet = reintento automático: sin aviso si falla. */
    void connect(String key, final boolean quiet) {
        final BtTransport.Peer p;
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
                Network n = wifiNet;
                if (n != null && sameSubnetVia(n, ip)) { try { n.bindSocket(s); } catch (Throwable ignored) {} }
                s.connect(new InetSocketAddress(ip, port), 5000);
                p.failUntil = 0;
                attach(s, true);
            } catch (Throwable e) {
                try { s.close(); } catch (Throwable ignored) {}
                p.failUntil = System.currentTimeMillis() + 60000; // no insistir por Wi-Fi durante 1 min: se usará el Bluetooth
                if (!quiet) cb.onTransportError("No se pudo conectar por Wi-Fi con " + (p.name.isEmpty() ? "el walkie" : p.name) + "; se probará por Bluetooth");
            } finally { synchronized (peers) { p.connecting = false; } cb.onPeersChanged(); }
        } });
    }

    /** Atar a la Wi-Fi solo si el compañero no está en otra red local (p. ej. quien comparte la zona Wi-Fi y además está en un router). */
    private boolean sameSubnetVia(Network n, String ip) {
        try {
            ConnectivityManager cm = (ConnectivityManager) ctx.getSystemService(Context.CONNECTIVITY_SERVICE);
            android.net.LinkProperties lp = cm.getLinkProperties(n);
            if (lp == null) return true;
            byte[] t = InetAddress.getByName(ip).getAddress();
            for (android.net.LinkAddress la : lp.getLinkAddresses()) {
                if (la.getAddress() instanceof Inet4Address && Subnet.contains(la.getAddress().getAddress(), la.getPrefixLength(), t)) return true;
            }
            return false;
        } catch (Throwable e) { return true; }
    }

    boolean failing(BtTransport.Peer p) { return p != null && System.currentTimeMillis() < p.failUntil; }

    @Override public void onFrame(SocketLink l, byte[] f) { cb.onLinkFrame(l, f); }
    @Override public void onClosed(SocketLink l) { links.remove(l); cb.onLinkDown(l); }

    List<SocketLink> links() { synchronized (links) { return new ArrayList<SocketLink>(links); } }
}
