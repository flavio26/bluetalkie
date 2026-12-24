package com.flavio26.bluetalkie;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** JSON mínimo para la versión de PC (solo escribir: los eventos hacia la interfaz). */
final class Json extends LinkedHashMap<String, Object> {
    Json put2(String k, Object v) { put(k, v); return this; }
    static Json obj(String k, Object v) { return new Json().put2(k, v); }
    static List<Object> arr() { return new ArrayList<Object>(); }

    @Override public String toString() { StringBuilder b = new StringBuilder(); write(b, this); return b.toString(); }

    static String stringify(Object o) { StringBuilder b = new StringBuilder(); write(b, o); return b.toString(); }

    @SuppressWarnings("unchecked")
    static void write(StringBuilder b, Object o) {
        if (o == null) b.append("null");
        else if (o instanceof String) quote(b, (String) o);
        else if (o instanceof Boolean || o instanceof Integer || o instanceof Long || o instanceof Short) b.append(o);
        else if (o instanceof Number) {
            double d = ((Number) o).doubleValue();
            if (Double.isNaN(d) || Double.isInfinite(d)) b.append('0'); else b.append(o);
        } else if (o instanceof Map) {
            b.append('{'); boolean first = true;
            for (Map.Entry<String, Object> e : ((Map<String, Object>) o).entrySet()) {
                if (!first) b.append(','); first = false;
                quote(b, e.getKey()); b.append(':'); write(b, e.getValue());
            }
            b.append('}');
        } else if (o instanceof Iterable) {
            b.append('['); boolean first = true;
            for (Object x : (Iterable<Object>) o) { if (!first) b.append(','); first = false; write(b, x); }
            b.append(']');
        } else quote(b, String.valueOf(o));
    }

    static void quote(StringBuilder b, String s) {
        b.append('"');
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"': b.append("\\\""); break;
                case '\\': b.append("\\\\"); break;
                case '\n': b.append("\\n"); break;
                case '\r': b.append("\\r"); break;
                case '\t': b.append("\\t"); break;
                default:
                    if (c < 0x20 || c == 0x2028 || c == 0x2029) b.append(String.format("\\u%04x", (int) c));
                    else b.append(c);
            }
        }
        b.append('"');
    }

    /** Lee un campo de texto de un JSON plano (respuesta de GitHub): suficiente para tag_name, html_url, body. */
    static String field(String json, String key) {
        if (json == null) return null;
        int k = json.indexOf("\"" + key + "\"");
        if (k < 0) return null;
        int c = json.indexOf(':', k + key.length() + 2);
        if (c < 0) return null;
        int i = c + 1;
        while (i < json.length() && Character.isWhitespace(json.charAt(i))) i++;
        if (i >= json.length()) return null;
        if (json.charAt(i) != '"') {
            int e = i; while (e < json.length() && ",}]".indexOf(json.charAt(e)) < 0) e++;
            return json.substring(i, e).trim();
        }
        StringBuilder b = new StringBuilder();
        for (i = i + 1; i < json.length(); i++) {
            char ch = json.charAt(i);
            if (ch == '"') return b.toString();
            if (ch == '\\' && i + 1 < json.length()) {
                char n = json.charAt(++i);
                switch (n) {
                    case 'n': b.append('\n'); break; case 'r': b.append('\r'); break; case 't': b.append('\t'); break;
                    case 'b': b.append('\b'); break; case 'f': b.append('\f'); break;
                    case 'u': if (i + 4 < json.length()) { b.append((char) Integer.parseInt(json.substring(i + 1, i + 5), 16)); i += 4; } break;
                    default: b.append(n);
                }
            } else b.append(ch);
        }
        return null;
    }
}
