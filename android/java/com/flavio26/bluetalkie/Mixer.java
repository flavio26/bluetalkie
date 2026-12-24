package com.flavio26.bluetalkie;

import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;

/**
 * Mezcla las voces entrantes (una cola anti-cortes por emisor) y los efectos de sonido
 * en bloques de FRAME muestras. Lógica pura, sin Android.
 */
public final class Mixer {
    public static final int RATE = 16000, FRAME = 640; // 40 ms
    static final int PREBUFFER = 3, MAX_QUEUE = 10;

    static final class Stream {
        final ArrayDeque<short[]> q = new ArrayDeque<short[]>();
        boolean playing, ending; short[] last, tail; int concealed;
        int level;
    }

    private final Map<Integer, Stream> streams = new HashMap<Integer, Stream>();
    private final ArrayDeque<short[]> fx = new ArrayDeque<short[]>();
    private int fxPos;
    private final RadioFx radio = new RadioFx(RATE);
    private boolean radioOn = true, muted;
    private float volume = 1f;
    private int[] acc = new int[FRAME];
    private int lastLevel;

    public synchronized void setRadio(boolean on) { radioOn = on; }
    public synchronized void setMuted(boolean m) { muted = m; }
    public synchronized void setVolume(float v) { volume = Math.max(0f, Math.min(2f, v)); }

    /** Bloque de voz decodificado de un emisor. */
    public synchronized void push(int origin, short[] pcm) {
        Stream s = streams.get(origin);
        if (s == null) { s = new Stream(); streams.put(origin, s); }
        s.ending = false;
        if (s.q.size() >= MAX_QUEUE) s.q.poll(); // limitar retardo: tiramos lo más viejo
        s.q.add(pcm);
    }

    /** El emisor soltó el botón: se reproduce lo que quede y se cierra. */
    public synchronized void end(int origin) { end(origin, null); }

    /** Igual que end(), y al terminar de sonar la voz se reproduce tail (pitido roger). */
    public synchronized void end(int origin, short[] tail) {
        Stream s = streams.get(origin);
        if (s != null) { s.ending = true; s.tail = tail; }
        else if (tail != null) fx.add(tail);
    }

    private void finished(Stream s) { if (s.tail != null) { fx.add(s.tail); s.tail = null; } }

    public synchronized boolean hasStream(int origin) { return streams.containsKey(origin); }
    public synchronized int queued(int origin) { Stream s = streams.get(origin); return s == null ? 0 : s.q.size(); }

    public synchronized void play(short[] sound) { if (sound != null && sound.length > 0) fx.add(sound); }
    public synchronized void clearFx() { fx.clear(); fxPos = 0; }

    /** Nivel (0..100) del último bloque mezclado, para el vúmetro. */
    public synchronized int level() { return lastLevel; }

    /** Rellena out[FRAME]; devuelve true si había algo sonando. */
    public synchronized boolean mix(short[] out) {
        java.util.Arrays.fill(acc, 0);
        boolean voice = false;
        Iterator<Map.Entry<Integer, Stream>> it = streams.entrySet().iterator();
        while (it.hasNext()) {
            Stream s = it.next().getValue();
            if (!s.playing) {
                if (s.q.size() >= PREBUFFER || (s.ending && !s.q.isEmpty())) s.playing = true;
                else { if (s.ending) { it.remove(); finished(s); } continue; }
            }
            short[] b = s.q.poll();
            if (b == null) {
                if (s.ending || s.concealed >= 3) { it.remove(); finished(s); continue; }
                // paquete perdido o con retraso: repetimos el último atenuado para no "cortar"
                s.concealed++;
                b = s.last;
                if (b == null) continue;
                float g = 0.5f / s.concealed;
                if (!muted) for (int i = 0; i < FRAME && i < b.length; i++) acc[i] += (int) (b[i] * g);
                voice = true;
                continue;
            }
            s.concealed = 0; s.last = b;
            if (!muted) for (int i = 0; i < FRAME && i < b.length; i++) acc[i] += b[i];
            voice = true;
        }
        if (voice && radioOn && !muted) radio.process(acc, FRAME);
        boolean any = voice && !muted;
        // efectos (pitidos), siempre audibles
        int i = 0;
        while (i < FRAME && !fx.isEmpty()) {
            short[] s = fx.peek();
            int n = Math.min(FRAME - i, s.length - fxPos);
            for (int k = 0; k < n; k++) acc[i + k] += s[fxPos + k];
            i += n; fxPos += n; any = true;
            if (fxPos >= s.length) { fx.poll(); fxPos = 0; }
        }
        long sum = 0;
        for (int k = 0; k < FRAME; k++) {
            int v = (int) (acc[k] * volume);
            if (v > 32767) v = 32767; else if (v < -32768) v = -32768;
            out[k] = (short) v;
            sum += (long) v * v;
        }
        lastLevel = any ? levelOf(sum, FRAME) : 0;
        return any;
    }

    static int levelOf(long sumSquares, int n) {
        double rms = Math.sqrt(sumSquares / (double) n);
        if (rms < 1) return 0;
        double db = 20 * Math.log10(rms / 32768.0); // -90..0
        return (int) Math.max(0, Math.min(100, (db + 60) * 100 / 60));
    }

    public static int level(short[] pcm, int n) {
        long s = 0;
        for (int i = 0; i < n; i++) s += (long) pcm[i] * pcm[i];
        return levelOf(s, n);
    }
}
