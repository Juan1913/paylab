package com.paylab.core.provider.paypal;

import com.paylab.core.util.Crypto;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;

/** Identificadores opacos de PayPal: 17 caracteres [0-9A-Z] (ordenes, capturas, autorizaciones, reembolsos). */
public final class PaypalIds {
    private static final char[] AL = "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZ".toCharArray();
    private static final SecureRandom RNG = new SecureRandom();
    private PaypalIds() {}

    public static boolean valid(String id) { return id != null && id.matches("[0-9A-Z]{17}"); }

    /** Id aleatorio (~88 bits), no secuencial ni derivable. */
    public static String newId() {
        char[] c = new char[17];
        for (int i = 0; i < 17; i++) c[i] = AL[RNG.nextInt(AL.length)];
        return new String(c);
    }
    private static String derive(String seed, int n) {
        try {
            byte[] d = MessageDigest.getInstance("SHA-256").digest(seed.getBytes(StandardCharsets.UTF_8));
            char[] c = new char[n];
            for (int i = 0; i < n; i++) c[i] = AL[(d[i] & 0xff) % AL.length];
            return new String(c);
        } catch (Exception e) { throw new IllegalStateException(e); }
    }
    /** payer_id estable por sesion (13 caracteres, como los ejemplos oficiales). */
    public static String payerId(String sessionId) { return derive("payer:" + sessionId, 13); }
    /** payee.merchant_id publico derivado del comercio (no expone el id interno). */
    public static String payeeId(String merchantId) { return derive("payee:" + merchantId, 13); }
    /** Id de evento de webhook estable por evento interno: WH-XXXXXXXXXXXXXXXXX-XXXXXXXXXXXXXXXXX. */
    public static String webhookEventId(String internalId) {
        return "WH-" + derive("wh1:" + internalId, 17) + "-" + derive("wh2:" + internalId, 17);
    }
    public static String hash(String s) { return Crypto.sha256Hex(s); }
}
