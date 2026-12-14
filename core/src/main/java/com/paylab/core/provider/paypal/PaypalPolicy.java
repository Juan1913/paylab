package com.paylab.core.provider.paypal;

/**
 * Politicas de laboratorio del perfil PayPal (ver docs/providers/paypal.md, "Cierre de puntos abiertos").
 */
public final class PaypalPolicy {
    private PaypalPolicy() {}
    public static final long DAY = 86_400L;
    /** Retencion de PayPal-Request-Id. DECISION DE LABORATORIO: 45 dias (unico dato oficial: ejemplo de reembolso, 45 dias). */
    public static final long IDEM_RETENTION_SECONDS = 45 * DAY;
    /** Autorizacion: honor 3 dias (garantia de fondos), capturable hasta 29 dias, anulada automaticamente al cumplirse 30. */
    public static final long AUTH_HONOR_SECONDS = 3 * DAY;
    public static final long AUTH_VALID_SECONDS = 29 * DAY;
    public static final long AUTH_VOID_SECONDS = 30 * DAY;

    /** Reintentos de webhook: 25 reintentos tras el primer intento, que cubren 3 dias (259200 s) exactos. */
    public static final long[] WEBHOOK_BACKOFF = backoff();
    private static long[] backoff() {
        long[] head = {60, 300, 600, 900, 1800, 3600, 3600};           // 7 reintentos en las primeras ~3 h
        long[] b = new long[25];
        System.arraycopy(head, 0, b, 0, head.length);
        long rest = 3 * DAY; for (long h : head) rest -= h;               // 18 reintentos repartidos en lo que queda
        long each = rest / 18;
        long acc = 0;
        for (int i = head.length; i < 25; i++) { b[i] = each; acc += each; }
        b[24] += rest - acc;
        return b;
    }

    public enum AuthPhase { HONORED, VALID, EXPIRED_CAPTURE, VOID_DUE }
    /** Fase de una autorizacion segun su antiguedad: [0,3d) honrada; [3d,29d) capturable sin garantia; [29d,30d) expirada para capturar; >=30d anulada. */
    public static AuthPhase phase(long ageSeconds) {
        if (ageSeconds >= AUTH_VOID_SECONDS) return AuthPhase.VOID_DUE;
        if (ageSeconds >= AUTH_VALID_SECONDS) return AuthPhase.EXPIRED_CAPTURE;
        if (ageSeconds >= AUTH_HONOR_SECONDS) return AuthPhase.VALID;
        return AuthPhase.HONORED;
    }
}
