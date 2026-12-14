package com.paylab.core.provider.stripe;

import com.paylab.core.provider.ProviderRefs;
import com.paylab.core.session.SessionRow;
import com.paylab.core.util.Crypto;
import com.paylab.core.vault.Vault;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * Traduccion del modelo canonico a los objetos de Stripe (checkout.session, payment_intent, event).
 * No depende de SessionService (el adaptador lo usa y SessionService depende, via WebhookService, de los adaptadores).
 *
 * <p>Mapeo (decisiones de laboratorio marcadas con [LAB]):
 * <pre>
 *  canonico            checkout.session            payment_intent
 *  CREATED             open / unpaid               requires_payment_method
 *  PENDING_AUTH        open / unpaid               processing
 *  THREEDS_REQUIRED    open / unpaid               requires_action (next_action.redirect_to_url)
 *  APPROVED            complete / paid             succeeded
 *  DECLINED  [LAB]     expired / unpaid            requires_payment_method + last_payment_error
 *  EXPIRED/CANCELLED   expired / unpaid            canceled
 *  ERROR     [LAB]     expired / unpaid            requires_payment_method + last_payment_error
 * </pre>
 * En Stripe real un rechazo deja la sesion abierta para reintentar; aqui el rechazo del nucleo es terminal.
 */
@Component
public class StripeViews {
    public record Att(String code, String result, String brand, String last4, String threeDs) {}
    private final JdbcClient db; private final Vault vault;
    public StripeViews(JdbcClient db, Vault vault) { this.db = db; this.vault = vault; }

    // ---- funciones puras (probadas en tests) ----
    public static String sessionStatus(String canon) {
        return switch (canon) { case "CREATED", "PENDING_AUTH", "THREEDS_REQUIRED" -> "open"; case "APPROVED" -> "complete"; default -> "expired"; };
    }
    public static String paymentStatus(String canon) { return canon.equals("APPROVED") ? "paid" : "unpaid"; }
    public static String piStatus(String canon) {
        return switch (canon) {
            case "APPROVED" -> "succeeded"; case "EXPIRED", "CANCELLED" -> "canceled"; case "THREEDS_REQUIRED" -> "requires_action";
            case "PENDING_AUTH" -> "processing"; default -> "requires_payment_method"; };
    }
    /** Eventos de Stripe (en orden; el primero es el que viaja con el id del evento canonico) para un evento canonico. */
    public static List<String> eventTypes(String canonicalType, boolean hasAttempts) {
        return switch (canonicalType) {
            case "payment.approved" -> List.of("checkout.session.completed", "payment_intent.succeeded");
            case "payment.declined" -> List.of("payment_intent.payment_failed", "checkout.session.expired");
            case "payment.expired", "payment.cancelled" -> hasAttempts ? List.of("checkout.session.expired", "payment_intent.canceled") : List.of("checkout.session.expired");
            default -> List.of();
        };
    }
    /** last_payment_error a partir del codigo de respuesta del adquirente simulado. */
    public static Map<String, Object> lastError(String canon, Att a) {
        boolean failed = canon.equals("DECLINED") || canon.equals("ERROR") || (canon.equals("CREATED") && a != null && "error".equals(a.result()));
        if (!failed || a == null) return null;
        String code = a.code() == null ? "96" : a.code();
        String type = "card_error", c, decline = null, msg;
        switch (code) {
            case "51" -> { c = "card_declined"; decline = "insufficient_funds"; msg = "Your card has insufficient funds."; }
            case "54" -> { c = "expired_card"; msg = "Your card has expired."; }
            case "14" -> { c = "incorrect_number"; msg = "Your card number is incorrect."; }
            case "91", "96" -> { c = "processing_error"; msg = "An error occurred while processing your card. Try again in a little bit."; }
            case "FR" -> { c = "card_declined"; decline = "card_velocity_exceeded"; msg = "Your card was declined for making repeated attempts too frequently or exceeding its amount limit."; }
            case "3F" -> { type = "invalid_request_error"; c = "payment_intent_authentication_failure";
                msg = "The provided PaymentMethod has failed authentication. You can provide payment_method_data or a new PaymentMethod to attempt to fulfill this PaymentIntent again."; }
            default -> { c = "card_declined"; decline = "generic_decline"; msg = "Your card was declined."; }
        }
        Map<String, Object> e = new LinkedHashMap<>();
        e.put("code", c); if (decline != null) e.put("decline_code", decline);
        e.put("message", msg); e.put("type", type);
        return e;
    }
    static long epoch(java.time.OffsetDateTime t) { return t.toEpochSecond(); }
    static String derivedId(String prefix, String seed) { return prefix + Crypto.sha256Hex(seed).substring(0, 24); }

    // ---- consultas ----
    public boolean hasAttempts(String sessionId) {
        return db.sql("SELECT count(*) FROM payment_attempts WHERE session_id=?").param(sessionId).query(Integer.class).single() > 0;
    }
    public Att lastAttempt(String sessionId) {
        return db.sql("SELECT response_code,result,brand,last4,three_ds FROM payment_attempts WHERE session_id=? ORDER BY created_at DESC LIMIT 1")
                .param(sessionId).query((rs, i) -> new Att(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4), rs.getString(5))).optional().orElse(null);
    }

    /** client_secret del PaymentIntent (cifrado en reposo). Solo para comparar o devolver al propietario; nunca se registra. */
    public String secretOf(ProviderRefs.Ref pi) { return vault.decrypt(pi.data().get("client_secret_enc")); }

    // ---- objetos ----
    /** checkout.session. {@code canon}: estado canonico (de la fila, o de la instantanea en un evento). */
    public Map<String, Object> session(String canon, SessionRow row, ProviderRefs.Ref cs, ProviderRefs.Ref pi, String checkoutUrl, boolean expandLineItems) {
        Map<String, String> d = cs.data();
        boolean open = sessionStatus(canon).equals("open");
        Map<String, Object> o = new LinkedHashMap<>();
        o.put("id", cs.ref()); o.put("object", "checkout.session");
        o.put("amount_subtotal", row.amount()); o.put("amount_total", row.amount());
        o.put("cancel_url", d.get("cancel_url")); o.put("client_reference_id", d.get("client_reference_id"));
        o.put("created", epoch(row.createdAt())); o.put("currency", row.currency().toLowerCase(java.util.Locale.ROOT));
        o.put("customer_details", canon.equals("APPROVED") && d.get("customer_email") != null ? Map.of("email", d.get("customer_email")) : null);
        o.put("customer_email", d.get("customer_email")); o.put("expires_at", epoch(row.expiresAt()));
        o.put("livemode", false); o.put("locale", d.get("locale"));
        o.put("metadata", d.get("metadata") == null ? Map.of() : StripeJson.readMap(d.get("metadata")));
        o.put("mode", "payment");
        o.put("payment_intent", (hasAttempts(row.id()) || canon.equals("APPROVED") || canon.equals("DECLINED")) ? pi.ref() : null);
        o.put("payment_method_options", d.get("request_3ds") == null ? Map.of() : Map.of("card", Map.of("request_three_d_secure", d.get("request_3ds"))));
        o.put("payment_method_types", List.of("card"));
        o.put("payment_status", paymentStatus(canon)); o.put("status", sessionStatus(canon));
        o.put("success_url", d.get("success_url")); o.put("ui_mode", "hosted_page");
        o.put("url", open ? checkoutUrl : null);
        if (expandLineItems) {
            List<Map<String, Object>> data = new ArrayList<>();
            for (Map<String, Object> li : StripeJson.readList(d.getOrDefault("line_items", "[]"))) {
                long unit = ((Number) li.get("unit_amount")).longValue(), qty = ((Number) li.get("quantity")).longValue();
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("id", li.get("id")); m.put("object", "item");
                m.put("amount_subtotal", unit * qty); m.put("amount_total", unit * qty);
                m.put("currency", o.get("currency")); m.put("description", li.get("name")); m.put("quantity", qty);
                m.put("price", Map.of("object", "price", "currency", o.get("currency"), "type", "one_time", "unit_amount", unit));
                data.add(m);
            }
            o.put("line_items", Map.of("object", "list", "data", data, "has_more", false, "url", "/v1/checkout/sessions/" + cs.ref() + "/line_items"));
        }
        return o;
    }

    /** payment_intent. {@code includeSecret=false} en eventos (endurecimiento de laboratorio: client_secret nunca sale por webhook). */
    public Map<String, Object> paymentIntent(String canon, SessionRow row, ProviderRefs.Ref cs, ProviderRefs.Ref pi, String threeDsUrl, boolean includeSecret) {
        Att a = lastAttempt(row.id());
        String status = piStatus(canon);
        Map<String, Object> o = new LinkedHashMap<>();
        o.put("id", pi.ref()); o.put("object", "payment_intent");
        o.put("amount", row.amount()); o.put("amount_received", status.equals("succeeded") ? row.amount() : 0);
        o.put("cancellation_reason", status.equals("canceled") ? (canon.equals("CANCELLED") ? "requested_by_customer" : "abandoned") : null);
        o.put("capture_method", "automatic");
        if (includeSecret) o.put("client_secret", vault.decrypt(pi.data().get("client_secret_enc")));
        o.put("confirmation_method", "automatic");
        o.put("created", epoch(row.createdAt())); o.put("currency", row.currency().toLowerCase(java.util.Locale.ROOT));
        o.put("customer", null); o.put("description", null);
        o.put("last_payment_error", lastError(canon, a));
        boolean charged = status.equals("succeeded") || (status.equals("requires_payment_method") && a != null && lastError(canon, a) != null && a.last4() != null);
        o.put("latest_charge", charged ? derivedId("ch_", pi.ref()) : null);
        o.put("livemode", false);
        o.put("metadata", cs.data().get("metadata") == null ? Map.of() : StripeJson.readMap(cs.data().get("metadata")));
        o.put("next_action", status.equals("requires_action") && threeDsUrl != null
                ? Map.of("type", "redirect_to_url", "redirect_to_url", Map.of("return_url", cs.data().get("success_url"), "url", threeDsUrl)) : null);
        o.put("payment_method", status.equals("succeeded") || (a != null && a.last4() != null && !status.equals("canceled")) ? derivedId("pm_", pi.ref()) : null);
        o.put("payment_method_options", Map.of("card", Map.of("request_three_d_secure", cs.data().getOrDefault("request_3ds", "automatic"))));
        o.put("payment_method_types", List.of("card"));
        o.put("status", status);
        return o;
    }

    /** Objeto Event (snapshot). Orden de campos como en la documentacion oficial. */
    public static Map<String, Object> event(String id, String type, long created, Map<String, Object> object, int pendingWebhooks) {
        Map<String, Object> e = new LinkedHashMap<>();
        e.put("id", id); e.put("object", "event"); e.put("api_version", StripeAuth.API_VERSION); e.put("created", created);
        e.put("data", Map.of("object", object)); e.put("livemode", false); e.put("pending_webhooks", pendingWebhooks);
        Map<String, Object> req = new LinkedHashMap<>(); req.put("id", null); req.put("idempotency_key", null);
        e.put("request", req); e.put("type", type);
        return e;
    }
}
