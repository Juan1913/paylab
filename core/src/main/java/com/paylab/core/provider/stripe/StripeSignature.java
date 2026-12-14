package com.paylab.core.provider.stripe;

import com.paylab.core.util.Crypto;
import java.nio.charset.StandardCharsets;

/**
 * Firma de webhooks de Stripe: {@code Stripe-Signature: t=<ts>,v1=<hex>}, {@code v1 = HMAC_SHA256(clave, t + "." + cuerpo_crudo)}.
 *
 * <p>La CLAVE es la cadena completa {@code whsec_...} tal cual, como bytes UTF-8, SIN decodificar base64 ni quitar el prefijo.
 * Fuente primaria (cierre del punto abierto): stripe-java {@code Webhook.Util.computeHmacSha256}
 * ({@code new SecretKeySpec(key.getBytes(UTF_8), "HmacSHA256")}) y stripe-go {@code ComputeSignature}
 * ({@code hmac.New(sha256.New, []byte(secret))}). Ver docs/providers/stripe.md.
 */
public final class StripeSignature {
    /** Tolerancia por defecto de las librerias oficiales (Webhook.DEFAULT_TOLERANCE = 300 en stripe-java). */
    public static final long DEFAULT_TOLERANCE_SECONDS = 300;
    private StripeSignature() {}

    public static String v1(String whsec, long t, String rawBody) {
        return Crypto.hmacHex(whsec.getBytes(StandardCharsets.UTF_8), t + "." + rawBody);
    }
    public static String header(String whsec, long t, String rawBody) { return "t=" + t + ",v1=" + v1(whsec, t, rawBody); }

    /**
     * Verificacion equivalente a stripe-java {@code Webhook.Signature.verifyHeader}: se usan solo {@code t} y las entradas {@code v1}
     * (se ignoran v0 y desconocidas), comparacion en tiempo constante y tolerancia (solo rechaza marcas ANTIGUAS, como la oficial).
     */
    public static boolean verify(String header, String rawBody, String whsec, long nowEpoch, long tolerance) {
        if (header == null) return false;
        Long t = null; java.util.List<String> v1 = new java.util.ArrayList<>();
        for (String item : header.split(",")) {
            String[] kv = item.trim().split("=", 2);
            if (kv.length != 2) continue;
            if (kv[0].equals("t")) { try { t = Long.parseLong(kv[1]); } catch (NumberFormatException e) { return false; } }
            else if (kv[0].equals("v1")) v1.add(kv[1]);
        }
        if (t == null || v1.isEmpty()) return false;
        String expected = v1(whsec, t, rawBody);
        boolean match = false;
        for (String s : v1) match |= Crypto.ctEquals(expected, s);
        if (!match) return false;
        return !(tolerance > 0 && t < nowEpoch - tolerance);
    }
}
