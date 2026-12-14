package com.paylab.core.provider.payu;

import com.fasterxml.jackson.databind.JsonNode;
import com.paylab.core.obs.Events;
import com.paylab.core.session.SessionRow;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/**
 * Reports (Queries) API 4.0: POST /payu/reports-api/4.0/service.cgi (PayU: api.payulatam.com/reports-api/4.0/service.cgi).
 * Comandos: PING, ORDER_DETAIL, ORDER_DETAIL_BY_REFERENCE_CODE, TRANSACTION_RESPONSE_DETAIL. Solo JSON (el XML de PayU no se emula).
 * Aislamiento: una orden/transaccion de otro comercio responde IGUAL que una inexistente.
 */
@RestController
public class PayuReportsController {
    private final PayuApi api; private final PayuState state; private final PayuOrders orders;
    public PayuReportsController(PayuApi api, PayuState state, PayuOrders orders) { this.api = api; this.state = state; this.orders = orders; }

    @PostMapping(path = "/payu/reports-api/4.0/service.cgi", consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<String> service(@RequestBody byte[] body, HttpServletRequest http) {
        try {
            var r = api.authenticate(body, http, "reports");
            switch (r.command()) {
                case "PING": return ok("ping");
                case "ORDER_DETAIL": {
                    String id = digits(r.root(), "orderId");
                    return ok(order(r, id).orElse(null));
                }
                case "ORDER_DETAIL_BY_REFERENCE_CODE": {
                    String ref = text(r.root(), "referenceCode");
                    if (ref == null || !ref.matches("[A-Za-z0-9_.:-]{1,64}")) throw new PayuApi.Fail("Invalid parameters");
                    List<Object> out = new ArrayList<>();
                    for (String id : state.ordersOfReference(r.cred().m().id(), ref)) order(r, id).ifPresent(out::add);
                    return ok(out);
                }
                case "TRANSACTION_RESPONSE_DETAIL": {
                    String tx = text(r.root(), "transactionId");
                    if (tx == null || !tx.matches("[0-9a-fA-F-]{36}")) throw new PayuApi.Fail("Invalid parameters");
                    return ok(transaction(r, tx.toLowerCase()).orElse(null));
                }
                default: throw new PayuApi.Fail("Unsupported command");
            }
        } catch (PayuApi.Fail f) {
            return PayuApi.json(f.http, PayuApi.m("code", "ERROR", "error", f.getMessage(), "result", null));
        }
    }

    private static ResponseEntity<String> ok(Object payload) {
        return PayuApi.json(200, PayuApi.m("code", "SUCCESS", "error", null, "result", PayuApi.m("payload", payload)));
    }
    private static String text(JsonNode root, String k) {
        JsonNode d = root.get("details");
        return d == null ? null : PayuApi.text(d.get(k));
    }
    /** orderId acepta numero o cadena numerica. */
    private static String digits(JsonNode root, String k) {
        JsonNode d = root.get("details"), n = d == null ? null : d.get(k);
        String v = n == null ? null : (n.isIntegralNumber() ? n.asText() : PayuApi.text(n));
        if (v == null || !v.matches("\\d{1,18}")) throw new PayuApi.Fail("Invalid parameters");
        return v;
    }

    /** Busca la orden SOLO en el comercio autenticado; otro comercio = inexistente (se registra el intento). */
    private Optional<Map<String, Object>> order(PayuApi.Req r, String orderId) {
        String mid = r.cred().m().id();
        var ref = state.refs().find(PayuState.PROFILE, "order", orderId, mid);
        if (ref.isEmpty()) { denied(orderId, mid, "order"); return Optional.empty(); }
        var s = orders.sessions().find(ref.get().sessionId(), mid);
        return s.map(sr -> view(r.cred(), sr, ref.get().data()));
    }
    private Optional<Object> transaction(PayuApi.Req r, String tx) {
        String mid = r.cred().m().id();
        var ref = state.refs().find(PayuState.PROFILE, "txn", tx, mid);
        if (ref.isEmpty()) { denied(tx, mid, "transaction"); return Optional.empty(); }
        var s = orders.sessions().find(ref.get().sessionId(), mid);
        if (s.isEmpty()) return Optional.empty();
        var data = state.orderOfSession(s.get().id()).orElse(Map.of());
        Object tr = txResponse(s.get(), data);
        return Optional.<Object>ofNullable(tr);
    }
    private void denied(String id, String mid, String kind) {
        if (state.refs().findAny(PayuState.PROFILE, kind.equals("order") ? "order" : "txn", id).isPresent())
            Events.log("session_not_found", "profile", "payu", "scope", "other_merchant", "kind", kind, "merchant_id", mid);
    }

    // ---- vistas
    private Map<String, Object> txResponse(SessionRow s, Map<String, String> data) {
        boolean final_ = !s.status().equals("CREATED") && !s.status().equals("PENDING_AUTH") && !s.status().equals("THREEDS_REQUIRED");
        var att = state.lastAttempt(s.id());
        if (!final_ && att.isEmpty()) return null; // aun sin transaccion
        var st = state.map(s.status(), att, data.get("gw"));
        var t = new LinkedHashMap<String, Object>();
        t.put("state", st.txState()); t.put("paymentNetworkResponseCode", null); t.put("paymentNetworkResponseErrorMessage", null);
        t.put("trazabilityCode", att.map(PayuState.Attempt::authCode).orElse(null));
        t.put("authorizationCode", s.status().equals("APPROVED") ? att.map(PayuState.Attempt::authCode).orElse(null) : null);
        t.put("pendingReason", st.txState().equals("PENDING") ? "AWAITING_NOTIFICATION" : null);
        t.put("responseCode", st.responseName()); t.put("errorCode", null); t.put("responseMessage", null);
        t.put("transactionDate", null); t.put("transactionTime", null);
        t.put("operationDate", s.createdAt() == null ? Instant.now().toEpochMilli() : s.createdAt().toInstant().toEpochMilli());
        t.put("extraParameters", null);
        return t;
    }

    private Map<String, Object> view(PayuMerchants.Cred c, SessionRow s, Map<String, String> data) {
        var att = state.lastAttempt(s.id());
        // Valores de `status` de la orden: la doc solo muestra CAPTURED. DECISION DE LAB (no verificada): NEW/IN_PROGRESS/CAPTURED/DECLINED/EXPIRED/CANCELLED/ERROR.
        String status = switch (s.status()) { case "APPROVED" -> "CAPTURED"; case "DECLINED" -> "DECLINED"; case "EXPIRED" -> "EXPIRED";
            case "CANCELLED" -> "CANCELLED"; case "ERROR" -> "ERROR"; case "CREATED" -> "NEW"; default -> "IN_PROGRESS"; };
        var o = new LinkedHashMap<String, Object>();
        o.put("id", Long.parseLong(data.get("orderId"))); o.put("accountId", Long.parseLong(data.get("accountId"))); o.put("status", status);
        o.put("referenceCode", s.reference()); o.put("description", data.get("description")); o.put("airlineCode", null);
        o.put("language", data.getOrDefault("language", "es")); o.put("notifyUrl", c.m().webhookUrl());
        var buyer = new LinkedHashMap<String, Object>();
        buyer.put("fullName", data.get("buyerFullName")); buyer.put("emailAddress", data.get("buyerEmail"));
        o.put("buyer", buyer); o.put("antifraudMerchantId", null); o.put("isTest", "1".equals(data.get("test")));
        List<Object> txs = new ArrayList<>();
        var tr = txResponse(s, data);
        if (tr != null) {
            var t = new LinkedHashMap<String, Object>();
            t.put("id", data.get("tx"));
            var cc = new LinkedHashMap<String, Object>();
            cc.put("maskedNumber", att.filter(a -> a.bin() != null).map(a -> a.bin() + "******" + a.last4()).orElse(null));
            t.put("creditCard", cc); t.put("type", "AUTHORIZATION_AND_CAPTURE");
            t.put("paymentMethod", att.map(a -> a.brand() == null ? null : a.brand().toUpperCase()).orElse(null)); t.put("paymentCountry", "CO");
            t.put("transactionResponse", tr);
            t.put("extraParameters", PayuApi.m("INSTALLMENTS_NUMBER", data.getOrDefault("installments", "1")));
            txs.add(t);
        }
        o.put("transactions", txs);
        var tv = PayuApi.m("value", PayuState.units(s.amount()), "currency", s.currency());
        o.put("additionalValues", PayuApi.m("TX_VALUE", tv));
        o.put("creationDate", s.createdAt() == null ? null : s.createdAt().toInstant().toEpochMilli());
        o.put("merchantId", Long.parseLong(c.merchantId()));
        o.put("processedTransactionId", tr != null && s.status().equals("APPROVED") ? data.get("tx") : null);
        return o;
    }
}
