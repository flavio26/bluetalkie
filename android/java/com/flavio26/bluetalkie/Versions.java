package com.flavio26.bluetalkie;

/** Utilidades puras (sin Android) para el aviso de actualización: comparar versiones y leer SHA256SUMS. */
final class Versions {
    private Versions() {}

    /** "v1.10.2" -> [1,10,2]. Ignora prefijos y sufijos no numéricos ("1.2.0-beta" -> [1,2,0]). */
    static int[] parse(String v) {
        if (v == null) return new int[0];
        String s = v.trim();
        int i = 0;
        while (i < s.length() && !Character.isDigit(s.charAt(i))) i++;
        s = s.substring(i);
        int end = 0;
        while (end < s.length() && (Character.isDigit(s.charAt(end)) || s.charAt(end) == '.')) end++;
        s = s.substring(0, end);
        if (s.isEmpty()) return new int[0];
        String[] p = s.split("\\.");
        int[] r = new int[p.length];
        for (int k = 0; k < p.length; k++) {
            try { r[k] = p[k].isEmpty() ? 0 : Integer.parseInt(p[k]); } catch (NumberFormatException e) { r[k] = 0; }
        }
        return r;
    }

    static int compare(String a, String b) {
        int[] x = parse(a), y = parse(b);
        for (int k = 0; k < Math.max(x.length, y.length); k++) {
            int u = k < x.length ? x[k] : 0, w = k < y.length ? y[k] : 0;
            if (u != w) return u < w ? -1 : 1;
        }
        return 0;
    }

    /** ¿latest es una versión válida y mayor que current? */
    static boolean newer(String latest, String current) {
        return parse(latest).length > 0 && compare(latest, current) > 0;
    }

    /** Huella SHA-256 del fichero en un SHA256SUMS ("<hex>  <nombre>" por línea). Null si no aparece. */
    static String sumFor(String sums, String fileName) {
        if (sums == null) return null;
        String only = null; int lines = 0;
        for (String line : sums.split("\\r?\\n")) {
            String t = line.trim();
            if (t.isEmpty()) continue;
            lines++;
            String[] p = t.split("\\s+", 2);
            if (p[0].length() != 64 || !p[0].matches("[0-9a-fA-F]{64}")) continue;
            String name = p.length > 1 ? p[1].replaceFirst("^\\*", "").trim() : "";
            if (name.equals(fileName)) return p[0].toLowerCase();
            if (name.isEmpty()) only = p[0].toLowerCase();
        }
        return lines == 1 ? only : null;
    }

    static String hex(byte[] d) {
        StringBuilder b = new StringBuilder(d.length * 2);
        for (byte x : d) b.append(Character.forDigit((x >> 4) & 15, 16)).append(Character.forDigit(x & 15, 16));
        return b.toString();
    }
}
