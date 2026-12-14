package com.paylab.core.provider.mercadopago;

import com.paylab.core.util.Crypto;
import java.nio.charset.StandardCharsets;
import java.util.Locale;

/**
 * Firma de webhooks de Mercado Pago (cabecera {@code x-signature: ts=<ms>,v1=<hex>}).
 * Evidencia (ver docs/providers/mercadopago.md, "Cierre de puntos abiertos"):
 * plantilla {@code id:[data.id_url];request-id:[x-request-id_header];ts:[ts_header];}, ts en milisegundos,
 * data.id alfanumerico en minusculas, valores ausentes se eliminan del manifest, HMAC-SHA256 hex con la clave secreta.
 */
final class MpSignature {
    private MpSignature() {}
    enum Result { OK, MALFORMED, BAD_SIGNATURE, STALE }
    record Parsed(String ts, String v1) {}

    /** Manifest literal. dataId va en minusculas; un valor vacio/ausente omite su par; ts siempre va. */
    static String manifest(String dataId, String requestId, String ts) {
        StringBuilder sb = new StringBuilder();
        if (dataId != null && !dataId.isEmpty()) sb.append("id:").append(dataId.toLowerCase(Locale.ROOT)).append(';');
        if (requestId != null && !requestId.isEmpty()) sb.append("request-id:").append(requestId).append(';');
        sb.append("ts:").append(ts).append(';');
        return sb.toString();
    }

    static String v1(String secret, String dataId, String requestId, String ts) {
        return Crypto.hmacHex(secret.getBytes(StandardCharsets.UTF_8), manifest(dataId, requestId, ts));
    }

    static String header(String secret, String dataId, String requestId, long tsMillis) {
        String ts = Long.toString(tsMillis);
        return "ts=" + ts + ",v1=" + v1(secret, dataId, requestId, ts);
    }

    /** Parte por ',' y cada parte por el primer '='. Devuelve null si falta ts o v1. */
    static Parsed parse(String header) {
        if (header == null) return null;
        String ts = null, v1 = null;
        for (String part : header.split(",")) {
            int i = part.indexOf('=');
            if (i < 1) continue;
            String k = part.substring(0, i).trim().toLowerCase(Locale.ROOT), v = part.substring(i + 1).trim();
            if (k.equals("ts") && !v.isEmpty()) ts = v;
            else if (k.equals("v1") && !v.isEmpty()) v1 = v;
        }
        return ts == null || v1 == null ? null : new Parsed(ts, v1);
    }

    /**
     * Verificacion de referencia (la del receptor). toleranceMillis &lt;= 0 desactiva la ventana (como el SDK Go por defecto);
     * el laboratorio recomienda 300000. Como el SDK, primero se valida la firma y despues la antiguedad.
     */
    static Result verify(String secret, String header, String dataId, String requestId, long nowMillis, long toleranceMillis) {
        Parsed p = parse(header);
        if (p == null || !p.ts().matches("\\d{1,16}")) return Result.MALFORMED;
        if (!Crypto.ctEquals(v1(secret, dataId, requestId, p.ts()), p.v1().toLowerCase(Locale.ROOT))) return Result.BAD_SIGNATURE;
        if (toleranceMillis > 0 && Math.abs(nowMillis - Long.parseLong(p.ts())) > toleranceMillis) return Result.STALE;
        return Result.OK;
    }
}
