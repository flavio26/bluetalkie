package com.flavio26.bluetalkie;

/** Cálculo de subred IPv4 (puro Java, probado en el JDK). */
final class Subnet {
    private Subnet() {}

    /** ¿target está en la red base/prefix? */
    static boolean contains(byte[] base, int prefix, byte[] target) {
        if (base == null || target == null || base.length != 4 || target.length != 4 || prefix < 0 || prefix > 32) return false;
        int b = toInt(base), t = toInt(target);
        int mask = prefix == 0 ? 0 : -1 << (32 - prefix);
        return (b & mask) == (t & mask);
    }

    static int toInt(byte[] a) { return ((a[0] & 0xFF) << 24) | ((a[1] & 0xFF) << 16) | ((a[2] & 0xFF) << 8) | (a[3] & 0xFF); }
}
