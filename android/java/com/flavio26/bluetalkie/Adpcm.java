package com.flavio26.bluetalkie;

/**
 * Códec IMA ADPCM (4 bits por muestra): voz 16 kHz a 64 kbit/s, 4:1 frente a PCM16.
 * Cada bloque es autónomo: cabecera [predictor int16][índice uint8][reservado] + nibbles,
 * así la pérdida de un paquete no corrompe los siguientes.
 */
public final class Adpcm {
    private Adpcm() {}

    static final int[] STEP = {
        7, 8, 9, 10, 11, 12, 13, 14, 16, 17, 19, 21, 23, 25, 28, 31, 34, 37, 41, 45,
        50, 55, 60, 66, 73, 80, 88, 97, 107, 118, 130, 143, 157, 173, 190, 209, 230,
        253, 279, 307, 337, 371, 408, 449, 494, 544, 598, 658, 724, 796, 876, 963,
        1060, 1166, 1282, 1411, 1552, 1707, 1878, 2066, 2272, 2499, 2749, 3024, 3327,
        3660, 4026, 4428, 4871, 5358, 5894, 6484, 7132, 7845, 8630, 9493, 10442, 11487,
        12635, 13899, 15289, 16818, 18500, 20350, 22385, 24623, 27086, 29794, 32767 };
    static final int[] INDEX = { -1, -1, -1, -1, 2, 4, 6, 8, -1, -1, -1, -1, 2, 4, 6, 8 };

    /** Estado del codificador; se conserva entre bloques para que la señal sea continua. */
    public static final class State { public int pred; public int index; }

    public static int encodedSize(int samples) { return 4 + (samples + 1) / 2; }

    /** Codifica n muestras de pcm[off..] en out[outOff..]; devuelve los bytes escritos. */
    public static int encode(short[] pcm, int off, int n, State st, byte[] out, int outOff) {
        int pred = st.pred, idx = st.index;
        out[outOff] = (byte) pred; out[outOff + 1] = (byte) (pred >> 8);
        out[outOff + 2] = (byte) idx; out[outOff + 3] = 0;
        int o = outOff + 4;
        for (int i = 0; i < n; i++) {
            int step = STEP[idx];
            int diff = pcm[off + i] - pred;
            int code = 0;
            if (diff < 0) { code = 8; diff = -diff; }
            int delta = step >> 3;
            if (diff >= step) { code |= 4; diff -= step; delta += step; }
            step >>= 1;
            if (diff >= step) { code |= 2; diff -= step; delta += step; }
            step >>= 1;
            if (diff >= step) { code |= 1; delta += step; }
            pred += (code & 8) != 0 ? -delta : delta;
            if (pred > 32767) pred = 32767; else if (pred < -32768) pred = -32768;
            idx += INDEX[code];
            if (idx < 0) idx = 0; else if (idx > 88) idx = 88;
            if ((i & 1) == 0) out[o] = (byte) code;
            else { out[o] = (byte) (out[o] | (code << 4)); o++; }
        }
        if ((n & 1) != 0) o++;
        st.pred = pred; st.index = idx;
        return o - outOff;
    }

    /** Decodifica un bloque; devuelve el número de muestras escritas en pcm[]. */
    public static int decode(byte[] in, int off, int len, short[] pcm, int pcmOff) {
        if (len < 4) return 0;
        int pred = (short) ((in[off] & 0xFF) | (in[off + 1] << 8));
        int idx = in[off + 2] & 0xFF;
        if (idx > 88) idx = 88;
        int n = (len - 4) * 2, p = pcmOff;
        if (pcm.length - pcmOff < n) n = pcm.length - pcmOff;
        for (int i = 0; i < n; i++) {
            int b = in[off + 4 + (i >> 1)] & 0xFF;
            int code = (i & 1) == 0 ? b & 15 : b >> 4;
            int step = STEP[idx];
            int delta = step >> 3;
            if ((code & 4) != 0) delta += step;
            if ((code & 2) != 0) delta += step >> 1;
            if ((code & 1) != 0) delta += step >> 2;
            pred += (code & 8) != 0 ? -delta : delta;
            if (pred > 32767) pred = 32767; else if (pred < -32768) pred = -32768;
            idx += INDEX[code];
            if (idx < 0) idx = 0; else if (idx > 88) idx = 88;
            pcm[p++] = (short) pred;
        }
        return n;
    }
}
