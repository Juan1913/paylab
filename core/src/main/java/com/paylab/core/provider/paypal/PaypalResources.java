package com.paylab.core.provider.paypal;

import com.paylab.core.config.Props;
import com.paylab.core.provider.ProviderRefs.Ref;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Component;

/**
 * Constructores de los recursos JSON de PayPal (orden, captura, autorizacion, reembolso). Sin acceso a SessionService
 * para poder usarse desde el adaptador sin dependencias circulares (SessionService -> WebhookService -> ProviderRegistry).
 * Los campos y enums salen de los esquemas oficiales (docs/providers/paypal.md); el literal exacto de algunas respuestas es ilustrativo.
 */
@Component
public class PaypalResources {
    public static final String KIND_ORDER = "order", KIND_CAPTURE = "capture", KIND_AUTH = "authorization", KIND_REFUND = "refund", KIND_IDEM = "idem";
    private final Props props;
    public PaypalResources(Props p) { props = p; }

    /** Base publica de la API del perfil (en PayPal real seria api-m.paypal.com). */
    public String api() { return props.publicBaseUrl() + "/paypal"; }

    public static String iso(Instant t) { return t.truncatedTo(ChronoUnit.SECONDS).toString(); }
    public static String iso(long epochSeconds) { return iso(Instant.ofEpochSecond(epochSeconds)); }

    static Map<String, Object> link(String href, String rel, String method) {
        Map<String, Object> l = new LinkedHashMap<>(); l.put("href", href); l.put("rel", rel); l.put("method", method); return l;
    }
    static Map<String, Object> amount(String currency, long minor) {
        Map<String, Object> a = new LinkedHashMap<>(); a.put("currency_code", currency); a.put("value", PaypalMoney.fmt(minor)); return a;
    }

    /** Orden completa. {@code checkoutUrl} solo si la sesion sigue abierta (enlace a la pagina alojada del nucleo). */
    public Map<String, Object> order(Ref o, String status, Instant created, String checkoutUrl, List<Map<String, Object>> captures, Map<String, Object> auth) {
        Map<String, String> d = o.data();
        long minor = Long.parseLong(d.get("amount"));
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", o.ref()); m.put("intent", d.get("intent")); m.put("status", status);
        if ("1".equals(d.get("source"))) {
            Map<String, Object> pp = new LinkedHashMap<>();
            if (List.of("APPROVED", "COMPLETED", "SAVED").contains(status)) { pp.put("account_status", "VERIFIED"); pp.put("email_address", "comprador.lab@example.test"); }
            m.put("payment_source", Map.of("paypal", pp));
        }
        Map<String, Object> pu = new LinkedHashMap<>();
        pu.put("reference_id", d.get("ref_id"));
        pu.put("amount", amount(d.get("currency"), minor));
        pu.put("payee", Map.of("merchant_id", PaypalIds.payeeId(o.merchantId())));
        Map<String, Object> pay = new LinkedHashMap<>();
        if (auth != null) pay.put("authorizations", List.of(auth));
        if (captures != null && !captures.isEmpty()) pay.put("captures", captures);
        if (!pay.isEmpty()) pu.put("payments", pay);
        m.put("purchase_units", List.of(pu));
        if (List.of("APPROVED", "COMPLETED", "SAVED").contains(status)) m.put("payer", payer(o.sessionId()));
        m.put("create_time", iso(created));
        m.put("links", orderLinks(o, status, checkoutUrl));
        return m;
    }

    public static Map<String, Object> payer(String sessionId) {
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("name", Map.of("given_name", "Comprador", "surname", "Laboratorio"));
        p.put("email_address", "comprador.lab@example.test");
        p.put("payer_id", PaypalIds.payerId(sessionId));
        return p;
    }

    List<Map<String, Object>> orderLinks(Ref o, String status, String checkoutUrl) {
        String self = api() + "/v2/checkout/orders/" + o.ref();
        List<Map<String, Object>> l = new ArrayList<>();
        l.add(link(self, "self", "GET"));
        boolean captureIntent = "CAPTURE".equals(o.data().get("intent"));
        // Enlace de aprobacion: payer-action cuando la orden se creo con payment_source (flujo de un paso),
        // approve cuando no (flujo de dos pasos). Fuente: https://developer.paypal.com/api/rest/integration/orders-api/v1-v2-migration
        if (checkoutUrl != null && ("CREATED".equals(status) || "PAYER_ACTION_REQUIRED".equals(status)))
            l.add(link(checkoutUrl, "1".equals(o.data().get("source")) ? "payer-action" : "approve", "GET"));
        if ("CREATED".equals(status) || "APPROVED".equals(status)) l.add(link(self, "update", "PATCH"));
        if ("CREATED".equals(status) || "APPROVED".equals(status)) l.add(link(self + (captureIntent ? "/capture" : "/authorize"), captureIntent ? "capture" : "authorize", "POST"));
        return l;
    }

    public Map<String, Object> capture(String id, Map<String, String> d, String orderId) {
        long minor = Long.parseLong(d.get("amount"));
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", id); m.put("status", d.get("status"));
        if ("PENDING".equals(d.get("status"))) m.put("status_details", Map.of("reason", "PENDING_REVIEW"));
        m.put("amount", amount(d.get("currency"), minor));
        m.put("final_capture", "true".equals(d.get("final")));
        m.put("seller_protection", Map.of("status", "ELIGIBLE", "dispute_categories", List.of("ITEM_NOT_RECEIVED", "UNAUTHORIZED_TRANSACTION")));
        m.put("create_time", iso(Long.parseLong(d.get("ts"))));
        m.put("update_time", iso(Long.parseLong(d.getOrDefault("uts", d.get("ts")))));
        List<Map<String, Object>> l = new ArrayList<>();
        l.add(link(api() + "/v2/payments/captures/" + id, "self", "GET"));
        if (List.of("COMPLETED", "PARTIALLY_REFUNDED").contains(d.get("status"))) l.add(link(api() + "/v2/payments/captures/" + id + "/refund", "refund", "POST"));
        l.add(link(api() + "/v2/checkout/orders/" + orderId, "up", "GET"));
        m.put("links", l);
        return m;
    }

    public Map<String, Object> authorization(String id, Map<String, String> d, String orderId) {
        long minor = Long.parseLong(d.get("amount"));
        String st = d.get("status");
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", id); m.put("status", st); m.put("amount", amount(d.get("currency"), minor));
        m.put("seller_protection", Map.of("status", "ELIGIBLE", "dispute_categories", List.of("ITEM_NOT_RECEIVED", "UNAUTHORIZED_TRANSACTION")));
        m.put("expiration_time", iso(Long.parseLong(d.get("ts")) + PaypalPolicy.AUTH_VALID_SECONDS));
        m.put("create_time", iso(Long.parseLong(d.get("ts"))));
        m.put("update_time", iso(Long.parseLong(d.getOrDefault("uts", d.get("ts")))));
        List<Map<String, Object>> l = new ArrayList<>();
        String self = api() + "/v2/payments/authorizations/" + id;
        l.add(link(self, "self", "GET"));
        if ("CREATED".equals(st) || "PARTIALLY_CAPTURED".equals(st)) {
            l.add(link(self + "/capture", "capture", "POST")); l.add(link(self + "/void", "void", "POST"));
            l.add(link(self + "/reauthorize", "reauthorize", "POST"));
        }
        l.add(link(api() + "/v2/checkout/orders/" + orderId, "up", "GET"));
        m.put("links", l);
        return m;
    }

    public Map<String, Object> refund(String id, Map<String, String> d) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", id); m.put("status", "COMPLETED"); m.put("amount", amount(d.get("currency"), Long.parseLong(d.get("amount"))));
        m.put("create_time", iso(Long.parseLong(d.get("ts")))); m.put("update_time", iso(Long.parseLong(d.get("ts"))));
        m.put("links", List.of(link(api() + "/v2/payments/refunds/" + id, "self", "GET"),
                link(api() + "/v2/payments/captures/" + d.get("capture"), "up", "GET")));
        return m;
    }
}
