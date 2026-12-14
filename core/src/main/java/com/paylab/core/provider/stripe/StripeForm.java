package com.paylab.core.provider.stripe;

import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Parser estricto de application/x-www-form-urlencoded con claves anidadas por corchetes
 * ({@code line_items[0][price_data][unit_amount]=1000}, {@code expand[]=line_items}). Devuelve un arbol de
 * {@code Map<String,Object>} cuyas hojas son String. Endurecido: limites de tamano/pares/profundidad, rechazo de
 * parametros duplicados o estructuras contradictorias (contaminacion de parametros) y de caracteres de control.
 */
public final class StripeForm {
    public static final int MAX_BYTES = 32 * 1024, MAX_PAIRS = 300, MAX_DEPTH = 6, MAX_KEY = 200, MAX_VALUE = 5000;
    private static final Pattern KEY = Pattern.compile("^([^\\[\\]]+)((?:\\[[^\\[\\]]*\\])*)$");
    private static final Pattern SEG = Pattern.compile("\\[([^\\[\\]]*)\\]");
    private StripeForm() {}

    @SuppressWarnings("unchecked")
    public static Map<String, Object> parse(String raw) {
        Map<String, Object> root = new LinkedHashMap<>();
        if (raw == null || raw.isEmpty()) return root;
        if (raw.length() > MAX_BYTES) throw StripeError.invalid("The request body is too large.", null);
        int pairs = 0;
        for (String pair : raw.split("&")) {
            if (pair.isEmpty()) continue;
            if (++pairs > MAX_PAIRS) throw StripeError.invalid("Too many parameters.", null);
            int eq = pair.indexOf('=');
            String k = dec(eq < 0 ? pair : pair.substring(0, eq)), v = dec(eq < 0 ? "" : pair.substring(eq + 1));
            if (k.length() > MAX_KEY || v.length() > MAX_VALUE) throw StripeError.invalid("Parameter too long: " + StripeError.safe(k), StripeError.safe(k));
            for (int i = 0; i < k.length(); i++) if (k.charAt(i) < 0x20 || k.charAt(i) == 0x7f) throw StripeError.invalid("Invalid parameter name.", null);
            var m = KEY.matcher(k);
            if (!m.matches()) throw StripeError.invalid("Invalid nested parameter: " + StripeError.safe(k), StripeError.safe(k));
            List<String> path = new ArrayList<>(); path.add(m.group(1));
            var sm = SEG.matcher(m.group(2)); while (sm.find()) path.add(sm.group(1));
            if (path.size() > MAX_DEPTH) throw StripeError.invalid("Parameter nested too deeply: " + StripeError.safe(k), StripeError.safe(k));
            Map<String, Object> cur = root;
            for (int i = 0; i < path.size(); i++) {
                String name = path.get(i); boolean last = i == path.size() - 1;
                if (name.isEmpty()) { if (i == 0) throw StripeError.invalid("Invalid parameter name.", null); name = String.valueOf(cur.size()); }
                if (last) {
                    if (cur.containsKey(name)) throw dup(k);
                    cur.put(name, v);
                } else {
                    Object child = cur.get(name);
                    if (child == null) { child = new LinkedHashMap<String, Object>(); cur.put(name, child); }
                    else if (!(child instanceof Map)) throw dup(k);
                    cur = (Map<String, Object>) child;
                }
            }
        }
        return root;
    }

    private static StripeError dup(String k) { return StripeError.invalid("Duplicate or conflicting parameter: " + StripeError.safe(k), StripeError.safe(k)); }
    private static String dec(String s) {
        try { return URLDecoder.decode(s, StandardCharsets.UTF_8); }
        catch (IllegalArgumentException e) { throw StripeError.invalid("Invalid URL-encoded request body.", null); }
    }

    /** Lista de pares {@code clave=valor} aplanados y ordenados: base del hash de idempotencia (independiente del orden de envio). */
    public static List<String> flatten(Map<String, Object> tree) {
        List<String> out = new ArrayList<>(); flat("", tree, out); Collections.sort(out); return out;
    }
    @SuppressWarnings("unchecked")
    private static void flat(String prefix, Object o, List<String> out) {
        if (o instanceof Map<?, ?> m) for (var e : ((Map<String, Object>) m).entrySet()) flat(prefix.isEmpty() ? e.getKey() : prefix + "[" + e.getKey() + "]", e.getValue(), out);
        else out.add(prefix + "=" + o);
    }
}
