package com.paylab.core.provider.placetopay;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Objeto {@code status} de WebCheckout: {status, reason, message, date}. El formato de fecha es el de PHP {@code date('c')}
 * (ISO 8601 con desplazamiento, sin fraccion), por ejemplo {@code 2021-11-30T15:08:27-05:00}. El laboratorio usa -05:00 fijo.
 * Los codigos de razon salen de los ejemplos oficiales del OpenAPI (no hay tabla publicada); ver docs/providers/placetopay.md.
 */
public record PtpStatus(String status, String reason, String message, String date) {
    static final ZoneOffset TZ = ZoneOffset.ofHours(-5);
    private static final DateTimeFormatter FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ssxxx");

    public static String fmt(Instant t) { return FMT.format(t.atOffset(TZ)); }
    public static String fmt(OffsetDateTime t) { return FMT.format(t.withOffsetSameInstant(TZ)); }
    public static String now() { return fmt(Instant.now()); }

    public Map<String, Object> toMap() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("status", status); m.put("reason", reason); m.put("message", message); m.put("date", date);
        return m;
    }

    // Respuestas de la API
    public static PtpStatus ok(String reason, String message) { return new PtpStatus("OK", reason, message, now()); }
    public static PtpStatus failed(String reason, String message) { return new PtpStatus("FAILED", reason, message, now()); }

    // Estados de sesion/pago
    public static PtpStatus pending(String date) { return new PtpStatus("PENDING", "PT", "The request is pending", date); }
    public static PtpStatus pendingConfirmation(String date) { return new PtpStatus("PENDING_CONFIRMATION", "PT", "Pending confirmation transaction", date); }
    public static PtpStatus approved(String date) { return new PtpStatus("APPROVED", "00", "The petition has been successfully approved", date); }
    public static PtpStatus rejected(String date) { return new PtpStatus("REJECTED", "XN", "The request has been rejected", date); }
    public static PtpStatus expired(String date) { return new PtpStatus("REJECTED", "XN", "The request has expired without an approved payment", date); }
    public static PtpStatus cancelledByMerchant(String date) { return new PtpStatus("REJECTED", "MC", "The request has been cancelled by the merchant", date); }
    public static PtpStatus cancelledByUser(String date) { return new PtpStatus("REJECTED", "?C", "The process has been cancelled by the user", date); }
    // Pagos parciales: el nucleo no los produce (allowPartial se rechaza al crear); se mantienen para fidelidad del contrato.
    public static PtpStatus approvedPartial(String date) { return new PtpStatus("APPROVED_PARTIAL", "P0", "The request is partially approved", date); }
    public static PtpStatus partialExpired(String date) { return new PtpStatus("PARTIAL_EXPIRED", "PX", "The request is expired or cancelled and payments were approved", date); }

    /** Estado canonico del nucleo -> estado de sesion de WebCheckout. */
    public static PtpStatus forSession(String canonical, boolean cancelledByMerchant, String date) {
        return switch (canonical) {
            case "APPROVED" -> approved(date);
            case "DECLINED", "ERROR" -> rejected(date);
            case "CANCELLED" -> cancelledByMerchant ? cancelledByMerchant(date) : cancelledByUser(date);
            case "EXPIRED" -> expired(date);
            default -> pending(date); // CREATED, PENDING_AUTH, THREEDS_REQUIRED
        };
    }
    public boolean isFinal() { return !"PENDING".equals(status) && !"PENDING_CONFIRMATION".equals(status); }
}
