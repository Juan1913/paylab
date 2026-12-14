package com.paylab.core.provider.stripe;

import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Formato de clave de laboratorio: {@code sk_test_lab_<8hex id><32hex secreto>} (analogo para rk_ y pk_).
 * Solo modo test: no existe ninguna clave {@code *_live_}. El id (8 hex) es comun a las tres claves del comercio y sirve de lookup.
 */
public final class StripeKeys {
    public record Key(String type, String id, String secret) {}
    private static final Pattern P = Pattern.compile("^(sk|rk|pk)_test_lab_([0-9a-f]{8})([0-9a-f]{32})$");
    private StripeKeys() {}

    public static Optional<Key> parse(String raw) {
        if (raw == null || raw.length() > 100) return Optional.empty();
        Matcher m = P.matcher(raw);
        return m.matches() ? Optional.of(new Key(m.group(1), m.group(2), m.group(3))) : Optional.empty();
    }
    /** Version enmascarada para mensajes de error (como hace Stripe: prefijo + **** + ultimos 4). */
    public static String mask(String raw) {
        if (raw == null) return "";
        String s = StripeError.safe(raw);
        int u = s.lastIndexOf('_');
        String prefix = s.length() > 8 ? s.substring(0, Math.min(s.length(), 8)) : s;
        return s.length() <= 12 ? prefix + "****" : prefix + "****" + s.substring(s.length() - 4);
    }
}
