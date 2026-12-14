package com.paylab.core.provider.wompi;

import com.paylab.core.provider.ProviderRefs;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/** Traduccion del estado/objetos canonicos al objeto "transaction" del proveedor. No depende de SessionService (evita ciclos con WebhookService). */
@Component
public class WompiViews {
    private final JdbcClient db;
    public WompiViews(JdbcClient db) { this.db = db; }

    /**
     * Estados canonicos -> Wompi. Decisiones de laboratorio: CANCELLED (el cliente abandona en la pagina alojada) -> VOIDED;
     * EXPIRED (sesion sin resolver) y ERROR -> ERROR; el resto (abiertos) -> PENDING.
     */
    public static String status(String canonical) {
        return switch (canonical) {
            case "APPROVED" -> "APPROVED";
            case "DECLINED" -> "DECLINED";
            case "CANCELLED" -> "VOIDED";
            case "EXPIRED", "ERROR" -> "ERROR";
            default -> "PENDING";
        };
    }

    record Card(String brand, String last4, String code) {}
    private Card lastCard(String sessionId) {
        return db.sql("SELECT brand,last4,response_code FROM payment_attempts WHERE session_id=? AND token IS NOT NULL ORDER BY created_at DESC LIMIT 1")
                .param(sessionId).query((rs, i) -> new Card(rs.getString(1), rs.getString(2), rs.getString(3))).optional().orElse(null);
    }
    static String message(String wompiStatus, String code) {
        if (wompiStatus.equals("DECLINED")) {
            if ("51".equals(code)) return "Fondos Insuficientes";
            if ("54".equals(code)) return "Tarjeta vencida";
            return "Transaccion rechazada";
        }
        if (wompiStatus.equals("VOIDED")) return "Transaccion anulada";
        if (wompiStatus.equals("ERROR")) return "Error en la autorizacion";
        return null;
    }

    /** Objeto transaction. {@code full} agrega merchant/taxes/created_at (consulta); el evento usa la forma reducida. */
    public Map<String, Object> transaction(ProviderRefs.Ref ref, String canonicalStatus, long amount, String currency, String createdAt,
                                           String checkoutUrl, String merchantName, boolean full) {
        String st = status(canonicalStatus);
        Map<String, String> d = ref.data();
        String pmType = d.getOrDefault("pm_type", "CARD");
        Map<String, Object> t = new LinkedHashMap<>();
        t.put("id", ref.ref());
        if (full) t.put("created_at", createdAt);
        t.put("amount_in_cents", amount);
        t.put("reference", d.get("reference"));
        t.put("customer_email", d.get("email"));
        t.put("currency", currency);
        t.put("payment_method_type", pmType);
        Map<String, Object> extra = new LinkedHashMap<>();
        String code = null;
        if (pmType.equals("CARD")) {
            Card c = lastCard(ref.sessionId());
            if (c != null) {
                code = c.code();
                extra.put("name", c.brand().toUpperCase(Locale.ROOT) + "-" + c.last4());
                extra.put("brand", c.brand().toUpperCase(Locale.ROOT)); extra.put("last_four", c.last4());
                if (code != null) extra.put("processor_response_code", code);
            } else if (checkoutUrl != null && st.equals("PENDING")) {
                // Extension de laboratorio: URL de la pagina de pago alojada (equivale a payment_method.extra.async_payment_url de PSE).
                extra.put("async_payment_url", checkoutUrl);
            }
        } else if (d.containsKey("pm_extra")) {
            for (String kv : d.get("pm_extra").split("&")) { int i = kv.indexOf('='); if (i > 0) extra.put(kv.substring(0, i), kv.substring(i + 1)); }
        }
        Map<String, Object> pm = new LinkedHashMap<>();
        pm.put("type", pmType); pm.put("extra", extra);
        t.put("payment_method", pm);
        t.put("redirect_url", d.get("redirect_url"));
        t.put("status", st);
        t.put("status_message", message(st, code));
        if (full) {
            Map<String, Object> mer = new LinkedHashMap<>();
            mer.put("name", merchantName); mer.put("legal_name", merchantName); mer.put("logo_url", null);
            t.put("merchant", mer);
            t.put("taxes", java.util.List.of());
        }
        return t;
    }
}
