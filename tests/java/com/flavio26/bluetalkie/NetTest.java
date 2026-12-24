package com.flavio26.bluetalkie;

import java.net.*;
import java.util.*;
import java.util.concurrent.*;

/** Pruebas de actualización (Versions), anuncio Wi-Fi (WifiBeacon) y enlaces TCP reales con la malla. Sin Android. */
public class NetTest {
    static int ok = 0, fail = 0;
    static void check(boolean c, String name) {
        if (c) { ok++; System.out.println("  ok  " + name); }
        else { fail++; System.out.println("  FALLO  " + name); }
    }

    /** Un walkie de prueba: su malla + enlaces SocketLink reales. */
    static final class Node implements SocketLink.Owner, Mesh.Listener {
        final Mesh mesh; final List<byte[]> got = new CopyOnWriteArrayList<byte[]>();
        final List<SocketLink> closed = new CopyOnWriteArrayList<SocketLink>();
        Node(int id) {
            mesh = new Mesh(id, new Mesh.Clock() { public long now() { return System.currentTimeMillis(); } });
            mesh.setProfile("N" + id, 1, 1); mesh.setListener(this);
        }
        public void onFrame(SocketLink l, byte[] f) { mesh.onReceive(l, f); }
        public void onClosed(SocketLink l) { closed.add(l); mesh.removeLink(l); }
        public void onRoster() {}
        public void onFrame(byte[] f) { got.add(f); }
    }

    /** Conecta a→b por TCP local con el transporte indicado. */
    static SocketLink[] link(Node a, Node b, String transport) throws Exception {
        ServerSocket ss = new ServerSocket(0, 1, InetAddress.getLoopbackAddress());
        Socket c = new Socket(InetAddress.getLoopbackAddress(), ss.getLocalPort());
        Socket s = ss.accept(); ss.close();
        c.setTcpNoDelay(true); s.setTcpNoDelay(true);
        SocketLink la = new SocketLink(c.getInputStream(), c.getOutputStream(), c, "127.0.0.1", true, transport, a);
        SocketLink lb = new SocketLink(s.getInputStream(), s.getOutputStream(), s, "127.0.0.1", false, transport, b);
        la.start(); lb.start(); a.mesh.addLink(la); b.mesh.addLink(lb);
        return new SocketLink[] { la, lb };
    }

    static boolean waitFor(java.util.function.BooleanSupplier c, long ms) throws InterruptedException {
        long end = System.currentTimeMillis() + ms;
        while (System.currentTimeMillis() < end) { if (c.getAsBoolean()) return true; Thread.sleep(10); }
        return c.getAsBoolean();
    }
    static int count(Node n, int type) { int k = 0; for (byte[] f : n.got) if (Proto.type(f) == type) k++; return k; }

    public static void main(String[] args) throws Exception {
        System.out.println("Versiones");
        check(Versions.newer("v1.1.0", "1.0.0"), "v1.1.0 es más nueva que 1.0.0");
        check(!Versions.newer("v1.0.0", "1.0.0"), "misma versión: no avisa");
        check(!Versions.newer("1.0.9", "1.1.0"), "versión vieja: no avisa");
        check(Versions.newer("1.10.0", "1.9.3"), "compara números, no texto (1.10 > 1.9)");
        check(!Versions.newer("", "1.0.0") && !Versions.newer("basura", "1.0.0"), "etiqueta inválida: no avisa");
        String h = "ab".repeat(32), h2 = "cd".repeat(32);
        check(h.equals(Versions.sumFor(h + "  BlueTalkie-1.1.0.apk\n" + h2 + "  otro.apk\n", "BlueTalkie-1.1.0.apk")), "SHA256SUMS: huella del APK correcto");
        check(Versions.sumFor(h2 + "  otro.apk\n", "BlueTalkie-1.1.0.apk") == null, "SHA256SUMS: sin entrada -> null (no instala)");
        check("00ff10".equals(Versions.hex(new byte[] { 0, -1, 16 })), "hex");

        System.out.println("Anuncio Wi-Fi");
        byte[] b = WifiBeacon.encode(0xCAFE1234, 47043, 7, 3, "Almacén Ñ");
        WifiBeacon w = WifiBeacon.decode(b, b.length);
        check(w != null && w.nodeId == 0xCAFE1234 && w.tcpPort == 47043 && w.channel == 7 && w.color == 3 && "Almacén Ñ".equals(w.name), "ida y vuelta con tildes");
        byte[] bad = b.clone(); bad[0] = 'X';
        check(WifiBeacon.decode(bad, bad.length) == null, "rechaza paquetes ajenos");
        check(WifiBeacon.decode(b, 10) == null, "rechaza paquetes cortados");
        byte[] longName = WifiBeacon.encode(5, 1, 1, 0, "ññññññññññññññññññññ");
        WifiBeacon wl = WifiBeacon.decode(longName, longName.length);
        check(wl != null && wl.name.length() == 12 && longName.length <= 14 + WifiBeacon.MAX_NAME, "nombre largo recortado sin romper UTF-8");
        check(WifiBeacon.decode(WifiBeacon.encode(0, 47043, 1, 0, "x"), 15) == null, "nodeId 0 inválido");

        System.out.println("Subred");
        byte[] me = { (byte) 192, (byte) 168, 43, 1 };
        check(Subnet.contains(me, 24, new byte[] { (byte) 192, (byte) 168, 43, (byte) 200 }), "192.168.43.200 en 192.168.43.0/24 (zona Wi-Fi)");
        check(!Subnet.contains(me, 24, new byte[] { (byte) 192, (byte) 168, 1, 20 }), "192.168.1.20 no está en la zona Wi-Fi");
        check(Subnet.contains(new byte[] { 10, 0, 0, 5 }, 8, new byte[] { 10, 99, 1, 2 }) && !Subnet.contains(me, 33, me), "prefijos /8 y prefijo inválido");

        System.out.println("Enlace TCP muerto");
        {
            Node d1 = new Node(0x500);
            ServerSocket ss = new ServerSocket(0, 1, InetAddress.getLoopbackAddress());
            Socket c1 = new Socket(InetAddress.getLoopbackAddress(), ss.getLocalPort());
            Socket mute = ss.accept(); ss.close(); // el otro extremo no contesta nunca (salió de la Wi-Fi sin cerrar)
            c1.setSoTimeout(1200);
            SocketLink dl = new SocketLink(c1.getInputStream(), c1.getOutputStream(), c1, "127.0.0.1", true, "wifi", d1);
            dl.start(); d1.mesh.addLink(dl);
            check(waitFor(dl::isClosed, 4000), "sin paquetes el enlace se cierra solo por tiempo (no se queda colgado)");
            mute.close();
        }

        System.out.println("Enlaces TCP (como en la Wi-Fi) con la malla");
        Node a = new Node(0x100), bn = new Node(0x200), c = new Node(0x300);
        link(a, bn, "wifi");
        check(waitFor(() -> a.mesh.isDirect(0x200) && bn.mesh.isDirect(0x100), 3000), "A y B se saludan por TCP");
        link(bn, c, "ble");
        check(waitFor(() -> bn.mesh.isDirect(0x300), 3000), "B y C por Bluetooth");
        a.mesh.broadcast(Proto.control(Proto.TALK_START, 0x100, a.mesh.nextSeq(), 1, 9));
        byte[] blk = new byte[Adpcm.encodedSize(Mixer.FRAME)];
        for (int i = 0; i < 50; i++) { a.mesh.broadcast(Proto.audio(0x100, a.mesh.nextSeq(), 1, 9, i, blk, blk.length)); Thread.sleep(2); }
        a.mesh.broadcast(Proto.control(Proto.TALK_END, 0x100, a.mesh.nextSeq(), 1, 9));
        check(waitFor(() -> count(c, Proto.TALK_END) == 1, 3000), "voz de A llega a C por relevo Wi-Fi → Bluetooth");
        check(count(c, Proto.AUDIO) >= 45, "llegan los bloques de audio: " + count(c, Proto.AUDIO) + "/50");

        System.out.println("Wi-Fi gana al Bluetooth");
        Node x = new Node(0x10), y = new Node(0x20);
        SocketLink[] btl = link(x, y, "ble");
        check(waitFor(() -> x.mesh.isDirect(0x20) && y.mesh.isDirect(0x10), 3000), "X–Y por Bluetooth");
        SocketLink[] wfl = link(x, y, "wifi");
        check(waitFor(() -> btl[0].isClosed() && btl[1].isClosed(), 3000), "al llegar la Wi-Fi se cierra el enlace Bluetooth");
        check(x.mesh.directLink(0x20) == wfl[0] && y.mesh.directLink(0x10) == wfl[1], "los dos lados se quedan con la Wi-Fi");
        check(!wfl[0].isClosed() && !wfl[1].isClosed(), "el enlace Wi-Fi sigue vivo");
        Node p = new Node(0x30), q = new Node(0x40);
        SocketLink[] w1 = link(p, q, "wifi");
        check(waitFor(() -> p.mesh.isDirect(0x40), 3000), "P–Q por Wi-Fi");
        SocketLink[] b1 = link(p, q, "ble");
        check(waitFor(() -> b1[0].isClosed() && b1[1].isClosed(), 3000), "un Bluetooth tardío no sustituye a la Wi-Fi");
        check(!w1[0].isClosed() && p.mesh.directLink(0x40) == w1[0], "Wi-Fi intacta");
        wfl[0].close();
        check(waitFor(() -> !x.mesh.isDirect(0x20) && !y.mesh.isDirect(0x10), 3000), "si se cae la Wi-Fi, ambos lo notan");

        System.out.println();
        System.out.println(ok + " pruebas correctas, " + fail + " fallos");
        System.exit(fail > 0 ? 1 : 0);
    }
}
