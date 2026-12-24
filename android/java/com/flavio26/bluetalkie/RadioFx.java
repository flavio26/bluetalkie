package com.flavio26.bluetalkie;

/**
 * "Sonido de walkie": paso banda 300–3400 Hz, compresión suave y un soplido muy bajo.
 * Biquads RBJ en coma flotante sobre el acumulador int del mezclador.
 */
public final class RadioFx {
    private final Biquad hp, lp, lp2;
    private int noise = 12345;

    public RadioFx(int rate) {
        hp = Biquad.highpass(rate, 320, 0.707);
        lp = Biquad.lowpass(rate, 3300, 0.707);
        lp2 = Biquad.lowpass(rate, 3300, 0.707);
    }

    public void process(int[] x, int n) {
        for (int i = 0; i < n; i++) {
            double v = x[i] / 32768.0;
            v = hp.run(v);
            v = lp2.run(lp.run(v));
            v *= 1.6;
            v = v / (1 + Math.abs(v) * 0.55);         // saturación suave tipo altavoz pequeño
            noise = noise * 1103515245 + 12345;
            v += ((noise >> 16) & 0x7FFF) / 32768.0 * 0.004 - 0.002; // soplido
            x[i] = (int) (v * 32767);
        }
    }

    static final class Biquad {
        final double b0, b1, b2, a1, a2; double z1, z2;
        Biquad(double b0, double b1, double b2, double a0, double a1, double a2) {
            this.b0 = b0 / a0; this.b1 = b1 / a0; this.b2 = b2 / a0; this.a1 = a1 / a0; this.a2 = a2 / a0;
        }
        double run(double x) {
            double y = b0 * x + z1;
            z1 = b1 * x - a1 * y + z2;
            z2 = b2 * x - a2 * y;
            return y;
        }
        static Biquad lowpass(int rate, double f, double q) {
            double w = 2 * Math.PI * f / rate, c = Math.cos(w), a = Math.sin(w) / (2 * q);
            return new Biquad((1 - c) / 2, 1 - c, (1 - c) / 2, 1 + a, -2 * c, 1 - a);
        }
        static Biquad highpass(int rate, double f, double q) {
            double w = 2 * Math.PI * f / rate, c = Math.cos(w), a = Math.sin(w) / (2 * q);
            return new Biquad((1 + c) / 2, -(1 + c), (1 + c) / 2, 1 + a, -2 * c, 1 - a);
        }
    }
}
