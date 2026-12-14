package com.paylab.core.util;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

public final class Crypto {
    private static final SecureRandom RNG = new SecureRandom();
    private static final char[] B32 = "abcdefghijklmnopqrstuvwxyz234567".toCharArray();
    private Crypto() {}

    public static byte[] hmac(byte[] key, String data) {
        try {
            Mac m = Mac.getInstance("HmacSHA256");
            m.init(new SecretKeySpec(key, "HmacSHA256"));
            return m.doFinal(data.getBytes(StandardCharsets.UTF_8));
        } catch (Exception e) { throw new IllegalStateException(e); }
    }
    public static String hmacHex(byte[] key, String data) { return hex(hmac(key, data)); }
    public static String sha256Hex(String s) {
        try { return hex(MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8))); }
        catch (Exception e) { throw new IllegalStateException(e); }
    }
    public static boolean ctEquals(String a, String b) {
        if (a == null || b == null) return false;
        return MessageDigest.isEqual(a.getBytes(StandardCharsets.UTF_8), b.getBytes(StandardCharsets.UTF_8));
    }
    public static String hex(byte[] b) {
        StringBuilder sb = new StringBuilder(b.length * 2);
        for (byte x : b) sb.append(String.format("%02x", x));
        return sb.toString();
    }
    public static byte[] random(int n) { byte[] b = new byte[n]; RNG.nextBytes(b); return b; }
    /** Identificador opaco, no secuencial: prefijo + 26 caracteres base32 (128 bits). */
    public static String id(String prefix) {
        byte[] b = random(16); StringBuilder sb = new StringBuilder(prefix);
        long buf = 0; int bits = 0;
        for (byte x : b) { buf = (buf << 8) | (x & 0xff); bits += 8;
            while (bits >= 5) { sb.append(B32[(int) ((buf >> (bits - 5)) & 31)]); bits -= 5; } }
        if (bits > 0) sb.append(B32[(int) ((buf << (5 - bits)) & 31)]);
        return sb.toString();
    }
}
