package com.flavio26.bluetalkie;

import javax.sound.sampled.AudioFormat;
import javax.sound.sampled.AudioSystem;
import javax.sound.sampled.DataLine;
import javax.sound.sampled.SourceDataLine;
import javax.sound.sampled.TargetDataLine;

/**
 * Altavoz y micrófono del PC (javax.sound). Trabaja a 16 kHz como los móviles; si la tarjeta
 * no admite 16 kHz se abre a 32 o 48 kHz y se convierte (factor entero).
 */
final class DeskAudio {
    interface MicSink { void onMicFrame(short[] pcm, int level); }
    interface Errors { void onAudioError(String msg); }

    static final int[] RATES = { 16000, 48000, 32000 };
    private static final int FRAME = Mixer.FRAME;

    private final Mixer mixer;
    private final Errors errors;
    private volatile boolean playing, recording;
    private Thread playThread, recThread;
    private volatile int rxLevel, micGen;
    private boolean warnedOut;
    float agc = 1f;

    DeskAudio(Mixer mixer, Errors errors) { this.mixer = mixer; this.errors = errors; }

    int rxLevel() { return rxLevel; }
    boolean isRecording() { return recording; }

    synchronized void startPlayback() {
        if (playing) return;
        playing = true;
        playThread = new Thread(new Runnable() { public void run() { playLoop(); } }, "audio-out");
        playThread.setDaemon(true);
        playThread.setPriority(Thread.MAX_PRIORITY);
        playThread.start();
    }

    synchronized void stopPlayback() {
        playing = false;
        if (playThread != null) playThread.interrupt();
        playThread = null;
    }

    static AudioFormat format(int rate) { return new AudioFormat(rate, 16, 1, true, false); }

    private void playLoop() {
        short[] buf = new short[FRAME];
        while (playing) {
            SourceDataLine line = null;
            int factor = 1;
            try {
                for (int rate : RATES) {
                    try {
                        AudioFormat f = format(rate);
                        SourceDataLine l = (SourceDataLine) AudioSystem.getLine(new DataLine.Info(SourceDataLine.class, f));
                        l.open(f, FRAME * 2 * (rate / Mixer.RATE) * 3);
                        line = l; factor = rate / Mixer.RATE; break;
                    } catch (Throwable ignored) {}
                }
                if (line == null) throw new IllegalStateException("sin salida de audio");
                line.start();
                byte[] out = new byte[FRAME * 2 * factor];
                short prev = 0;
                while (playing) {
                    mixer.mix(buf);
                    rxLevel = mixer.level();
                    prev = toBytes(buf, factor, out, prev);
                    line.write(out, 0, out.length); // bloquea al ritmo del altavoz
                }
            } catch (Throwable e) {
                rxLevel = 0;
                if (!warnedOut && playing) { warnedOut = true; errors.onAudioError("No se pudo abrir el altavoz del PC; se reintentará"); }
            } finally {
                if (line != null) { try { line.stop(); line.close(); } catch (Throwable ignored) {} }
            }
            if (playing) {
                // sin altavoz (auriculares desenchufados...): vaciar el mezclador para que no se acumule y reintentar
                long until = System.currentTimeMillis() + 2000;
                while (playing && System.currentTimeMillis() < until) {
                    mixer.mix(buf);
                    try { Thread.sleep(40); } catch (InterruptedException ie) { return; }
                }
            }
        }
    }

    /** PCM 16 kHz -> bytes little endian a 16 kHz·factor con interpolación lineal. Devuelve la última muestra. */
    static short toBytes(short[] pcm, int factor, byte[] out, short prev) {
        int o = 0;
        for (short v : pcm) {
            for (int k = 1; k <= factor; k++) {
                int s = factor == 1 ? v : prev + (v - prev) * k / factor;
                out[o++] = (byte) s; out[o++] = (byte) (s >> 8);
            }
            prev = v;
        }
        return prev;
    }

    /** Bytes little endian a 16 kHz·factor -> PCM 16 kHz (media de cada grupo). */
    static void fromBytes(byte[] in, int factor, short[] pcm) {
        for (int i = 0; i < pcm.length; i++) {
            int sum = 0;
            for (int k = 0; k < factor; k++) {
                int b = (i * factor + k) * 2;
                sum += (short) ((in[b] & 0xFF) | (in[b + 1] << 8));
            }
            pcm[i] = (short) (sum / factor);
        }
    }

    /** Control automático de ganancia sencillo: los micros de PC suelen sonar bajos. */
    static float gain(short[] pcm, float g) {
        int peak = 1;
        for (short v : pcm) { int a = Math.abs((int) v); if (a > peak) peak = a; }
        float want = Math.min(4f, Math.max(1f, 14000f / peak));
        if (peak < 300) want = g; // silencio: no subir el ruido de fondo
        g = want < g ? want : g + (want - g) * 0.04f;
        for (int i = 0; i < pcm.length; i++) {
            int v = (int) (pcm[i] * g);
            pcm[i] = (short) (v > 32767 ? 32767 : v < -32768 ? -32768 : v);
        }
        return g;
    }

    /** Empieza a grabar; cada 40 ms entrega un bloque al sink. */
    synchronized void startMic(final MicSink sink) {
        if (recording) return;
        recording = true;
        final int gen = ++micGen;
        recThread = new Thread(new Runnable() {
            public void run() {
                TargetDataLine line = null;
                int factor = 1;
                try {
                    for (int rate : RATES) {
                        try {
                            AudioFormat f = format(rate);
                            TargetDataLine l = (TargetDataLine) AudioSystem.getLine(new DataLine.Info(TargetDataLine.class, f));
                            l.open(f, FRAME * 2 * (rate / Mixer.RATE) * 4);
                            line = l; factor = rate / Mixer.RATE; break;
                        } catch (Throwable ignored) {}
                    }
                    if (line == null) throw new IllegalStateException("mic");
                    line.start();
                    byte[] raw = new byte[FRAME * 2 * factor];
                    while (live(gen)) {
                        int got = 0;
                        while (got < raw.length && live(gen)) {
                            int n = line.read(raw, got, raw.length - got);
                            if (n < 0) throw new IllegalStateException("read");
                            got += n;
                        }
                        if (got < raw.length) break;
                        short[] pcm = new short[FRAME];
                        fromBytes(raw, factor, pcm);
                        agc = gain(pcm, agc);
                        sink.onMicFrame(pcm, Mixer.level(pcm, FRAME));
                    }
                } catch (Throwable e) {
                    if (live(gen)) errors.onAudioError("No se pudo abrir el micrófono. Revisa Configuración de Windows > Privacidad > Micrófono");
                } finally {
                    synchronized (DeskAudio.this) { if (gen == micGen) recording = false; }
                    if (line != null) { try { line.stop(); line.close(); } catch (Throwable ignored) {} }
                }
            }
        }, "audio-in");
        recThread.setDaemon(true);
        recThread.setPriority(Thread.MAX_PRIORITY);
        recThread.start();
    }

    synchronized void stopMic() { recording = false; micGen++; recThread = null; }

    private boolean live(int gen) { return recording && gen == micGen; }
}
