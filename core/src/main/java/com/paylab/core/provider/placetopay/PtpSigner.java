package com.paylab.core.provider.placetopay;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.HexFormat;

/** Formulas de firma de WebCheckout (funciones puras, probadas con vectores oficiales). */
public final class PtpSigner {
    private static final SecureRandom RNG = new SecureRandom();
    /** requestId: entero entre 10^12 y 2^53-1 (seguro para JSON/JavaScript). */
    static final long ID_MIN = 1_000_000_000_000L, ID_MAX = (1L << 53) - 1;
    private PtpSigner() {}

    private static MessageDigest md(String alg) {
        try { return MessageDigest.getInstance(alg); } catch (NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
    }

    /** tranKey = Base64( SHA-256( nonce_crudo + seed + secretKey ) ), con el SHA-256 en binario crudo. */
    public static String tranKey(byte[] rawNonce, String seed, String secretKey) {
        MessageDigest d = md("SHA-256");
        d.update(rawNonce); d.update(seed.getBytes(StandardCharsets.UTF_8)); d.update(secretKey.getBytes(StandardCharsets.UTF_8));
        return Base64.getEncoder().encodeToString(d.digest());
    }

    /** Variante historica del SDK dnetix/redirection (algorithm=sha1). Solo para el vector oficial de las pruebas; el servidor NO la acepta. */
    static String tranKeySha1(byte[] rawNonce, String seed, String secretKey) {
        MessageDigest d = md("SHA-1");
        d.update(rawNonce); d.update(seed.getBytes(StandardCharsets.UTF_8)); d.update(secretKey.getBytes(StandardCharsets.UTF_8));
        return Base64.getEncoder().encodeToString(d.digest());
    }

    /** Firma de notificacion: "sha256:" + hex minuscula de SHA-256(requestId + status.status + status.date + secretKey). */
    public static String notificationSignature(long requestId, String status, String date, String secretKey) {
        return "sha256:" + hex(md("SHA-256"), requestId + status + date + secretKey);
    }

    /** Firma historica (sin prefijo, SHA-1 hex). Solo para pruebas con el vector oficial del SDK; el lab no la emite. */
    static String notificationSignatureSha1(String requestId, String status, String date, String secretKey) {
        return hex(md("SHA-1"), requestId + status + date + secretKey);
    }

    private static String hex(MessageDigest d, String s) { return HexFormat.of().formatHex(d.digest(s.getBytes(StandardCharsets.UTF_8))); }

    /** Entero aleatorio criptografico NO secuencial (ver docs/providers/placetopay.md, decision de laboratorio). */
    public static long randomId() { return ID_MIN + (RNG.nextLong() & Long.MAX_VALUE) % (ID_MAX - ID_MIN); }
}
