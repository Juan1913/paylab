package com.paylab.core.provider.wompi;

import com.paylab.core.util.Crypto;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** Formulas del perfil wompi (docs/providers/wompi.md). Funciones puras, sin estado. */
public final class WompiCrypto {
    private WompiCrypto() {}

    /**
     * Firma de integridad: SHA-256 hex (hash simple, NO HMAC) de Reference + AmountInCents + Currency [+ ExpirationTime] + IntegritySecret,
     * sin separadores. Fuente primaria: docs.wompi.co/en/docs/colombia/widget-checkout-web/ (vector oficial en los tests).
     */
    public static String integrity(String reference, long amountInCents, String currency, String expirationTime, String integritySecret) {
        return Crypto.sha256Hex(reference + amountInCents + currency + (expirationTime == null ? "" : expirationTime) + integritySecret);
    }

    /**
     * Checksum de eventos: SHA-256 de los valores de signature.properties (en orden, rutas dentro de data) + timestamp (entero UNIX)
     * + secreto de eventos. Se emite en MAYUSCULAS (como el ejemplo oficial); el receptor debe comparar sin distinguir mayusculas.
     */
    public static String eventChecksum(Map<String, Object> data, List<String> properties, long timestamp, String eventsSecret) {
        StringBuilder sb = new StringBuilder();
        for (String p : properties) sb.append(resolve(data, p));
        sb.append(timestamp).append(eventsSecret);
        return Crypto.sha256Hex(sb.toString()).toUpperCase(Locale.ROOT);
    }

    /** Resuelve una ruta tipo "transaction.id" dentro de data. */
    @SuppressWarnings("unchecked")
    static String resolve(Map<String, Object> data, String path) {
        Object cur = data;
        for (String part : path.split("\\.")) {
            if (!(cur instanceof Map)) throw new IllegalArgumentException("ruta invalida: " + path);
            cur = ((Map<String, Object>) cur).get(part);
        }
        return cur == null ? "" : String.valueOf(cur);
    }

    // ---- Tokens de aceptacion: JWT HS256 ({"alg":"HS256"} => cabecera eyJhbGciOiJIUzI1NiJ9 como en la doc oficial) ----
    private static final String HEADER = Base64.getUrlEncoder().withoutPadding().encodeToString("{\"alg\":\"HS256\"}".getBytes(StandardCharsets.UTF_8));

    public static String signJwt(String payloadJson, byte[] key) {
        String body = HEADER + "." + Base64.getUrlEncoder().withoutPadding().encodeToString(payloadJson.getBytes(StandardCharsets.UTF_8));
        return body + "." + Base64.getUrlEncoder().withoutPadding().encodeToString(Crypto.hmac(key, body));
    }

    /** Devuelve el JSON del payload si la firma es valida (tiempo constante); null en otro caso. */
    public static String verifyJwt(String jwt, byte[] key) {
        if (jwt == null || jwt.length() > 2048) return null;
        String[] p = jwt.split("\\.", -1);
        if (p.length != 3 || !p[0].equals(HEADER)) return null;
        try {
            String expected = Base64.getUrlEncoder().withoutPadding().encodeToString(Crypto.hmac(key, p[0] + "." + p[1]));
            if (!Crypto.ctEquals(expected, p[2])) return null;
            return new String(Base64.getUrlDecoder().decode(p[1]), StandardCharsets.UTF_8);
        } catch (IllegalArgumentException e) { return null; }
    }
}
