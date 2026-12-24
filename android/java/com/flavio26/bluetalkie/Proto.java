package com.flavio26.bluetalkie;

import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.Charset;

/**
 * Formato de paquete en el cable (big endian), precedido de longitud uint16:
 *   [tipo u8][ttl u8][origen i32][seq i32][carga...]
 * HELLO solo viaja un salto; el resto se reenvía por la malla con deduplicación (origen,seq).
 */
public final class Proto {
    private Proto() {}

    public static final int HELLO = 1, PRESENCE = 2, TALK_START = 3, AUDIO = 4, TALK_END = 5, CALL = 6, BYE = 7;
    public static final int HEADER = 10, MAX_FRAME = 4096, DEFAULT_TTL = 8;
    static final Charset UTF8 = Charset.forName("UTF-8");

    public static int type(byte[] f) { return f[0] & 0xFF; }
    public static int ttl(byte[] f) { return f[1] & 0xFF; }
    public static int origin(byte[] f) { return getInt(f, 2); }
    public static int seq(byte[] f) { return getInt(f, 6); }

    public static byte[] frame(int type, int origin, int seq, byte[] payload, int poff, int plen) {
        byte[] f = new byte[HEADER + plen];
        f[0] = (byte) type; f[1] = (byte) DEFAULT_TTL;
        putInt(f, 2, origin); putInt(f, 6, seq);
        if (plen > 0) System.arraycopy(payload, poff, f, HEADER, plen);
        return f;
    }

    /** Perfil del nodo: canal, color, nombre (≤ 24 bytes UTF-8). */
    public static byte[] profile(int channel, int color, String name) {
        byte[] n = clip(name == null ? "" : name, 24);
        byte[] p = new byte[3 + n.length];
        p[0] = (byte) channel; p[1] = (byte) color; p[2] = (byte) n.length;
        System.arraycopy(n, 0, p, 3, n.length);
        return p;
    }

    public static final class Profile {
        public final int channel, color; public final String name;
        Profile(int c, int k, String n) { channel = c; color = k; name = n; }
    }

    public static Profile readProfile(byte[] f) {
        if (f.length < HEADER + 3) return null;
        int len = Math.min(f[HEADER + 2] & 0xFF, f.length - HEADER - 3);
        return new Profile(f[HEADER] & 0xFF, f[HEADER + 1] & 0xFF, new String(f, HEADER + 3, len, UTF8));
    }

    /** Carga de audio: [canal u8][sesión u16][índice u16][bloque adpcm]. */
    public static byte[] audio(int origin, int seq, int channel, int session, int index, byte[] block, int len) {
        byte[] f = new byte[HEADER + 5 + len];
        f[0] = (byte) AUDIO; f[1] = (byte) DEFAULT_TTL;
        putInt(f, 2, origin); putInt(f, 6, seq);
        f[HEADER] = (byte) channel;
        f[HEADER + 1] = (byte) (session >> 8); f[HEADER + 2] = (byte) session;
        f[HEADER + 3] = (byte) (index >> 8); f[HEADER + 4] = (byte) index;
        System.arraycopy(block, 0, f, HEADER + 5, len);
        return f;
    }

    /** TALK_START / TALK_END / CALL: [canal u8][sesión u16]. */
    public static byte[] control(int type, int origin, int seq, int channel, int session) {
        byte[] p = { (byte) channel, (byte) (session >> 8), (byte) session };
        return frame(type, origin, seq, p, 0, 3);
    }

    public static int channelOf(byte[] f) { return f.length > HEADER ? f[HEADER] & 0xFF : 0; }
    public static int sessionOf(byte[] f) { return f.length > HEADER + 2 ? ((f[HEADER + 1] & 0xFF) << 8) | (f[HEADER + 2] & 0xFF) : 0; }
    public static int audioIndex(byte[] f) { return ((f[HEADER + 3] & 0xFF) << 8) | (f[HEADER + 4] & 0xFF); }
    public static int audioOffset() { return HEADER + 5; }

    /** Lee un paquete del flujo; null si el otro extremo cerró. */
    public static byte[] read(DataInputStream in) throws IOException {
        int len;
        try { len = in.readUnsignedShort(); } catch (java.io.EOFException e) { return null; }
        if (len < HEADER || len > MAX_FRAME) throw new IOException("paquete inválido " + len);
        byte[] f = new byte[len];
        in.readFully(f);
        return f;
    }

    public static byte[] withLength(byte[] f) {
        byte[] o = new byte[f.length + 2];
        o[0] = (byte) (f.length >> 8); o[1] = (byte) f.length;
        System.arraycopy(f, 0, o, 2, f.length);
        return o;
    }

    public static DataInputStream wrap(InputStream in) { return new DataInputStream(new java.io.BufferedInputStream(in, 8192)); }

    static byte[] clip(String s, int max) {
        byte[] b = s.getBytes(UTF8);
        if (b.length <= max) return b;
        int n = max;
        while (n > 0 && (b[n] & 0xC0) == 0x80) n--; // no partir un carácter
        byte[] o = new byte[n]; System.arraycopy(b, 0, o, 0, n); return o;
    }
    static int getInt(byte[] b, int o) {
        return ((b[o] & 0xFF) << 24) | ((b[o + 1] & 0xFF) << 16) | ((b[o + 2] & 0xFF) << 8) | (b[o + 3] & 0xFF);
    }
    static void putInt(byte[] b, int o, int v) {
        b[o] = (byte) (v >> 24); b[o + 1] = (byte) (v >> 16); b[o + 2] = (byte) (v >> 8); b[o + 3] = (byte) v;
    }
}
