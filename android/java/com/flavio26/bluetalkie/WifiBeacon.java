package com.flavio26.bluetalkie;

import java.nio.charset.StandardCharsets;

/**
 * Anuncio UDP que cada walkie envía a la red Wi-Fi para que los demás lo encuentren.
 * Formato: "BTWF" ver(1) nodeId(4) puertoTcp(2) canal(1) color(1) lenNombre(1) nombre(UTF-8).
 * Puro Java para poder probarlo fuera de Android.
 */
final class WifiBeacon {
    static final int PORT = 47042, VERSION = 1, MAX_NAME = 24;
    private static final byte[] MAGIC = { 'B', 'T', 'W', 'F' };

    int nodeId, tcpPort, channel, color;
    String name = "";

    static byte[] encode(int nodeId, int tcpPort, int channel, int color, String name) {
        byte[] n = clip(name == null ? "" : name);
        byte[] b = new byte[14 + n.length];
        System.arraycopy(MAGIC, 0, b, 0, 4);
        b[4] = VERSION;
        b[5] = (byte) (nodeId >>> 24); b[6] = (byte) (nodeId >>> 16); b[7] = (byte) (nodeId >>> 8); b[8] = (byte) nodeId;
        b[9] = (byte) (tcpPort >>> 8); b[10] = (byte) tcpPort;
        b[11] = (byte) channel; b[12] = (byte) color; b[13] = (byte) n.length;
        System.arraycopy(n, 0, b, 14, n.length);
        return b;
    }

    /** null si no es un anuncio de BlueTalkie válido. */
    static WifiBeacon decode(byte[] b, int len) {
        if (b == null || len < 14 || len > b.length) return null;
        for (int i = 0; i < 4; i++) if (b[i] != MAGIC[i]) return null;
        if ((b[4] & 0xFF) != VERSION) return null;
        int nl = b[13] & 0xFF;
        if (nl > MAX_NAME || 14 + nl > len) return null;
        WifiBeacon w = new WifiBeacon();
        w.nodeId = ((b[5] & 0xFF) << 24) | ((b[6] & 0xFF) << 16) | ((b[7] & 0xFF) << 8) | (b[8] & 0xFF);
        w.tcpPort = ((b[9] & 0xFF) << 8) | (b[10] & 0xFF);
        w.channel = b[11] & 0xFF; w.color = b[12] & 0xFF;
        w.name = new String(b, 14, nl, StandardCharsets.UTF_8);
        if (w.nodeId == 0 || w.tcpPort == 0) return null;
        return w;
    }

    /** Recorta a MAX_NAME bytes sin partir un carácter UTF-8. */
    static byte[] clip(String s) {
        byte[] u = s.getBytes(StandardCharsets.UTF_8);
        if (u.length <= MAX_NAME) return u;
        int end = MAX_NAME;
        while (end > 0 && (u[end] & 0xC0) == 0x80) end--;
        byte[] r = new byte[end];
        System.arraycopy(u, 0, r, 0, end);
        return r;
    }
}
