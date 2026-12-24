package com.flavio26.bluetalkie;

/** Sonidos de radio sintetizados a 16 kHz: chasquido de squelch, pitido "roger", llamada. */
public final class Sfx {
    private Sfx() {}
    static final int R = Mixer.RATE;

    static short[] tone(double[] freqs, double[] durs, double amp) {
        int total = 0;
        for (double d : durs) total += (int) (d * R);
        short[] o = new short[total];
        int p = 0; double ph = 0;
        for (int k = 0; k < freqs.length; k++) {
            int n = (int) (durs[k] * R);
            for (int i = 0; i < n; i++) {
                double env = Math.min(1, Math.min(i / (0.004 * R), (n - i) / (0.006 * R)));
                ph += 2 * Math.PI * freqs[k] / R;
                double v = Math.sin(ph) * 0.8 + Math.sin(ph * 3) * 0.12; // algo de cuerpo
                o[p++] = (short) (v * env * amp * 32767);
            }
        }
        return o;
    }

    static short[] noise(double dur, double amp, double decay, int seed) {
        int n = (int) (dur * R);
        short[] o = new short[n];
        int s = seed; double lp = 0, hp = 0, prev = 0;
        for (int i = 0; i < n; i++) {
            s = s * 1103515245 + 12345;
            double w = ((s >> 16) & 0x7FFF) / 16384.0 - 1;
            lp += (w - lp) * 0.55;               // quitamos agudos
            hp = 0.96 * (hp + lp - prev); prev = lp; // y graves
            double env = Math.exp(-decay * i / (double) n) * Math.min(1, i / (0.003 * R));
            o[i] = (short) (hp * env * amp * 32767);
        }
        return o;
    }

    static short[] concat(short[]... parts) {
        int n = 0; for (short[] p : parts) n += p.length;
        short[] o = new short[n]; int k = 0;
        for (short[] p : parts) { System.arraycopy(p, 0, o, k, p.length); k += p.length; }
        return o;
    }

    /** Se abre el squelch: alguien empieza a hablar. */
    public static short[] squelchOpen() { return noise(0.07, 0.35, 3, 7); }

    /** Fin de transmisión: pitido roger + "kssh" de cola. */
    public static short[] roger() {
        return concat(tone(new double[] { 1400, 1050 }, new double[] { 0.055, 0.075 }, 0.32), noise(0.16, 0.4, 4, 99));
    }

    /** Al pulsar el PTT propio. */
    public static short[] txStart() { return tone(new double[] { 880, 1320 }, new double[] { 0.035, 0.045 }, 0.25); }

    /** Al soltar el PTT propio. */
    public static short[] txEnd() { return tone(new double[] { 1320, 880 }, new double[] { 0.03, 0.05 }, 0.22); }

    /** Canal ocupado / error. */
    public static short[] busy() { return tone(new double[] { 440, 0, 440 }, new double[] { 0.09, 0.05, 0.09 }, 0.3); }

    /** Tono de llamada (botón CALL). */
    public static short[] call() {
        double[] f = new double[12], d = new double[12];
        for (int i = 0; i < 12; i++) { f[i] = (i % 2 == 0) ? 1760 : 1320; d[i] = 0.075; }
        return concat(tone(f, d, 0.33), new short[(int) (0.12 * R)], tone(f, d, 0.33));
    }

    /** Pitido de conexión de un compañero. */
    public static short[] join() { return tone(new double[] { 660, 990, 1320 }, new double[] { 0.05, 0.05, 0.08 }, 0.22); }
    public static short[] leave() { return tone(new double[] { 990, 660 }, new double[] { 0.06, 0.1 }, 0.2); }
}
