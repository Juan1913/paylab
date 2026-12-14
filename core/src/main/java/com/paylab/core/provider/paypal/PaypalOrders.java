package com.paylab.core.provider.paypal;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.paylab.core.config.Props;
import com.paylab.core.merchant.Merchant;
import com.paylab.core.obs.Events;
import com.paylab.core.provider.ProviderRefs;
import com.paylab.core.provider.ProviderRefs.Ref;
import com.paylab.core.security.ApiException;
import com.paylab.core.session.SessionRow;
import com.paylab.core.session.SessionService;
import com.paylab.core.util.Crypto;
import com.paylab.core.webhook.WebhookService;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

/**
 * Logica de Orders v2 y Payments v2 sobre el modelo canonico. El estado propio de PayPal (capturas, autorizaciones, reembolsos)
 * vive en provider_refs (data JSON); la sesion canonica aporta aprobacion/cancelacion/expiracion.
 * Todas las mutaciones por orden se serializan con un cerrojo por sesion (nodo unico, igual que el RateLimiter del nucleo).
 */
@Service
public class PaypalOrders {
    public static final String P = PaypalAuth.PROFILE;
    public record Resp(int status, Map<String, Object> body, String sessionId) {}

    private final SessionService sessions; private final ProviderRefs refs; private final WebhookService webhooks;
    private final JdbcClient db; private final PaypalResources res; private final ObjectMapper om; private final Props props;
    private final ReentrantLock[] locks = new ReentrantLock[256];
    private final boolean mockEnabled; private final long pendingSeconds;

    public PaypalOrders(SessionService s, ProviderRefs r, WebhookService w, JdbcClient db, PaypalResources res, ObjectMapper om, Props props) {
        sessions = s; refs = r; webhooks = w; this.db = db; this.res = res; this.om = om; this.props = props;
        for (int i = 0; i < locks.length; i++) locks[i] = new ReentrantLock();
        mockEnabled = !"false".equalsIgnoreCase(System.getenv().getOrDefault("PAYPAL_MOCK_ENABLED", "true"));
        long ps = 30;
        try { ps = Math.max(1, Long.parseLong(System.getenv().getOrDefault("PAYPAL_PENDING_CAPTURE_SECONDS", "30").trim())); } catch (NumberFormatException ignored) { }
        pendingSeconds = ps;
    }

    // ------------------------------------------------------------------ utilidades
    private <T> T locked(String key, Supplier<T> f) {
        ReentrantLock l = locks[(key.hashCode() & 0x7fffffff) % locks.length];
        l.lock();
        try { return f.get(); } finally { l.unlock(); }
    }
    private static long now() { return Instant.now().getEpochSecond(); }

    JsonNode parse(String raw, boolean required) {
        if (raw == null || raw.isBlank()) {
            if (required) throw PaypalException.invalid(null, "MALFORMED_REQUEST_JSON", "The request JSON is not well formed.");
            return om.createObjectNode();
        }
        if (raw.length() > 60_000) throw PaypalException.invalid(null, "MALFORMED_REQUEST_JSON", "The request body is too large.");
        try {
            JsonNode n = om.reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).readTree(raw);
            if (n == null || !n.isObject()) throw new IllegalArgumentException();
            return n;
        } catch (Exception e) { throw PaypalException.invalid(null, "MALFORMED_REQUEST_JSON", "The request JSON is not well formed."); }
    }

    /** Hash del cuerpo canonico (claves ordenadas): el reenvio con otro orden/espacios sigue siendo el mismo cuerpo. */
    String canonicalHash(JsonNode n) { return Crypto.sha256Hex(canon(n)); }
    private String canon(JsonNode n) {
        if (n.isObject()) {
            StringBuilder sb = new StringBuilder("{");
            List<String> names = new ArrayList<>(); n.fieldNames().forEachRemaining(names::add); Collections.sort(names);
            for (String k : names) sb.append(k.length()).append(':').append(k).append('=').append(canon(n.get(k))).append(',');
            return sb.append('}').toString();
        }
        if (n.isArray()) { StringBuilder sb = new StringBuilder("["); n.forEach(x -> sb.append(canon(x)).append(',')); return sb.append(']').toString(); }
        return n.getNodeType() + ":" + n.asText();
    }

    static void checkRequestId(String id) {
        if (id == null) return;
        // Esquema oficial: 1..10000 caracteres. (En la practica el tope lo impone el limite de cabeceras del servidor.)
        if (id.isEmpty() || id.length() > 10000 || !id.matches("[\\x20-\\x7E]+"))
            throw new PaypalException(400, "INVALID_REQUEST", PaypalException.INVALID_REQUEST_MSG)
                    .headerDetail("PayPal-Request-Id", "INVALID_PARAMETER_VALUE", "PayPal-Request-Id must be 1 to 10000 printable characters.");
    }

    /** PayPal-Mock-Response: {"mock_application_codes":"CODIGO"}. Formato verificado; la lista de codigos soportados es decision de laboratorio. */
    String mockCode(String h) {
        if (!mockEnabled || h == null || h.isBlank()) return null;
        try {
            if (h.length() > 200) throw new IllegalArgumentException();
            JsonNode n = om.readTree(h);
            JsonNode c = n == null ? null : n.get("mock_application_codes");
            if (c == null || !c.isTextual() || !c.asText().matches("[A-Z_]{3,64}")) throw new IllegalArgumentException();
            return c.asText();
        } catch (Exception e) {
            throw new PaypalException(400, "INVALID_REQUEST", PaypalException.INVALID_REQUEST_MSG)
                    .headerDetail("PayPal-Mock-Response", "INVALID_PARAMETER_SYNTAX", "Expected {\"mock_application_codes\":\"<ERROR_NAME>\"}.");
        }
    }
    private static final Set<String> MOCK_422 = Set.of("INSTRUMENT_DECLINED", "TRANSACTION_REFUSED", "PAYER_ACTION_REQUIRED", "ORDER_NOT_APPROVED",
            "ORDER_ALREADY_CAPTURED", "ORDER_ALREADY_AUTHORIZED", "DUPLICATE_INVOICE_ID", "AUTHORIZATION_VOIDED", "CAPTURE_FULLY_REFUNDED");
    /** Devuelve true si el codigo es PENDING_CAPTURE (no es error: fuerza una captura PENDING). Lanza el error simulado en otro caso. */
    private boolean applyMock(String code, boolean capturing) {
        if (code == null) return false;
        Events.log("paypal_mock_response", "code", code);
        if (capturing && "PENDING_CAPTURE".equals(code)) return true;
        if (MOCK_422.contains(code)) throw PaypalException.unprocessable(code, "Simulated by PayPal-Mock-Response.");
        if ("INTERNAL_SERVER_ERROR".equals(code)) throw PaypalException.internal();
        throw PaypalException.invalid("PayPal-Mock-Response", "INVALID_PARAMETER_VALUE", "Unsupported mock_application_codes value.");
    }

    private Ref own(String kind, String id, Merchant m) {
        Optional<Ref> r = PaypalIds.valid(id) ? refs.find(P, kind, id, m.id()) : Optional.empty();
        if (r.isEmpty()) {
            // Objeto de otro comercio == objeto inexistente (misma respuesta); el log distingue el motivo.
            boolean other = PaypalIds.valid(id) && refs.findAny(P, kind, id).isPresent();
            Events.log("session_not_found", "profile", P, "kind", kind, "scope", other ? "other_merchant" : "unknown");
            throw PaypalException.notFound();
        }
        return r.get();
    }
    private String uniqueId(String kind) {
        String id; do { id = PaypalIds.newId(); } while (refs.findAny(P, kind, id).isPresent());
        return id;
    }
    private void save(String kind, String id, String sessionId, String merchantId, Map<String, String> d) { refs.put(P, kind, id, sessionId, merchantId, d); }

    // ---- idempotencia (PayPal-Request-Id)
    private Resp idem(Merchant m, String scope, String requestId, String bodyHash, Supplier<Resp> action) {
        checkRequestId(requestId);
        if (requestId == null) return action.get();
        String key = Crypto.sha256Hex(m.id() + "|" + scope + "|" + requestId);
        Optional<Ref> prev = refs.find(P, PaypalResources.KIND_IDEM, key, m.id());
        if (prev.isPresent() && now() - Long.parseLong(prev.get().data().get("ts")) < PaypalPolicy.IDEM_RETENTION_SECONDS) {
            Map<String, String> d = prev.get().data();
            if (!d.get("rh").equals(bodyHash)) {
                Events.log("paypal_idempotency_conflict", "merchant_id", m.id(), "scope", scope);
                // DECISION DE LABORATORIO: el comportamiento real con cuerpo distinto no esta documentado.
                throw PaypalException.unprocessable("DUPLICATE_REQUEST_ID", "The PayPal-Request-Id was already used with a different request body.");
            }
            Events.log("paypal_idempotent_replay", "merchant_id", m.id(), "scope", scope);
            try {
                Map<String, Object> body = d.get("body").isEmpty() ? null : om.readValue(d.get("body"), new com.fasterxml.jackson.core.type.TypeReference<Map<String, Object>>() {});
                return new Resp(Integer.parseInt(d.get("st")), body, prev.get().sessionId());
            } catch (Exception e) { throw PaypalException.internal(); }
        }
        Resp r = action.get();
        if (r.status() >= 200 && r.status() < 300) {
            try {
                Map<String, String> d = new LinkedHashMap<>();
                d.put("rh", bodyHash); d.put("st", String.valueOf(r.status())); d.put("ts", String.valueOf(now()));
                d.put("body", r.body() == null ? "" : om.writeValueAsString(r.body()));
                refs.put(P, PaypalResources.KIND_IDEM, key, r.sessionId(), m.id(), d);
            } catch (Exception e) { throw PaypalException.internal(); }
        }
        return r;
    }

    private static boolean rep(String prefer, boolean dflt) {
        if (prefer == null) return dflt;
        String p = prefer.replace(" ", "").toLowerCase(Locale.ROOT);
        if (p.contains("return=representation")) return true;
        if (p.contains("return=minimal")) return false;
        return dflt;
    }

    // ------------------------------------------------------------------ eventos de webhook
    private void emit(String merchantId, Map<String, String> orderData, String sessionId, String eventType, String resourceType, String summary, Map<String, Object> resource) {
        Map<String, Object> snap = new LinkedHashMap<>();
        snap.put("id", sessionId); snap.put("status", "APPROVED"); snap.put("reference", orderData.get("ref_id"));
        snap.put("amount", Long.parseLong(orderData.get("amount"))); snap.put("currency", orderData.get("currency"));
        snap.put("resource_type", resourceType); snap.put("summary", summary); snap.put("resource", resource);
        webhooks.enqueue(merchantId, "paypal." + eventType, sessionId, snap);
    }
    private static String money(Map<String, String> d) { return "$ " + PaypalMoney.fmt(Long.parseLong(d.get("amount"))) + " " + d.get("currency"); }

    // ------------------------------------------------------------------ crear orden
    record Parsed(String intent, String refId, String currency, long minor, boolean source, String returnUrl, String cancelUrl) {}
    private static final Set<String> USER_ACTION = Set.of("CONTINUE", "PAY_NOW"), SHIPPING = Set.of("GET_FROM_FILE", "NO_SHIPPING", "SET_PROVIDED_ADDRESS"),
            LANDING = Set.of("LOGIN", "GUEST_CHECKOUT", "NO_PREFERENCE", "BILLING");

    private static void enumField(JsonNode ctx, String f, Set<String> allowed, String path) {
        JsonNode n = ctx.get(f);
        if (n == null || n.isNull()) return;
        if (!n.isTextual() || !allowed.contains(n.asText())) throw PaypalException.invalid(path + "/" + f, "INVALID_PARAMETER_VALUE", "The value of a field is invalid.");
    }

    Parsed validate(JsonNode b) {
        JsonNode intent = b.get("intent");
        if (intent == null || intent.isNull()) throw PaypalException.invalid("/intent", "MISSING_REQUIRED_PARAMETER", "A required field / parameter is missing.");
        if (!intent.isTextual() || !Set.of("CAPTURE", "AUTHORIZE").contains(intent.asText()))
            throw PaypalException.invalid("/intent", "INVALID_PARAMETER_VALUE", "The value of a field is invalid.");
        JsonNode pus = b.get("purchase_units");
        if (pus == null || !pus.isArray()) throw PaypalException.invalid("/purchase_units", "MISSING_REQUIRED_PARAMETER", "A required field / parameter is missing.");
        if (pus.isEmpty()) throw PaypalException.invalid("/purchase_units", "INVALID_ARRAY_MIN_ITEMS", "The number of items in an array is less than the minimum allowed.");
        if (pus.size() > 10) throw PaypalException.invalid("/purchase_units", "INVALID_ARRAY_MAX_ITEMS", "The number of items in an array exceeds the maximum allowed.");
        // DECISION DE LABORATORIO: una orden = una sesion canonica = un solo purchase_unit.
        if (pus.size() > 1) throw PaypalException.unprocessable("/purchase_units", "MULTIPLE_PURCHASE_UNITS_NOT_SUPPORTED", "The lab supports a single purchase_unit per order.");
        JsonNode pu = pus.get(0);
        if (!pu.isObject()) throw PaypalException.invalid("/purchase_units/0", "INVALID_PARAMETER_SYNTAX", "The value of a field does not conform to the expected format.");
        JsonNode am = pu.get("amount");
        if (am == null || !am.isObject()) throw PaypalException.invalid("/purchase_units/0/amount", "MISSING_REQUIRED_PARAMETER", "A required field / parameter is missing.");
        String path = "/purchase_units/0/amount";
        String cur = PaypalMoney.currency(am, path);
        long minor = PaypalMoney.minor(am, path);
        PaypalMoney.checkBreakdown(am, cur, minor, path);
        String refId = "default";
        JsonNode rid = pu.get("reference_id");
        if (rid != null && !rid.isNull()) {
            // El nucleo guarda la referencia en 1..64 caracteres (PayPal admite hasta 256): limite de laboratorio.
            if (!rid.isTextual() || rid.asText().isBlank() || rid.asText().length() > 64)
                throw PaypalException.invalid("/purchase_units/0/reference_id", "INVALID_STRING_LENGTH", "The value of a field should be between 1 and 64 characters (lab limit).");
            refId = rid.asText();
        }
        JsonNode ps = b.get("payment_source");
        boolean source = false; JsonNode ctx = null; String ctxPath = "/application_context";
        if (ps != null && !ps.isNull()) {
            if (!ps.isObject()) throw PaypalException.invalid("/payment_source", "INVALID_PARAMETER_SYNTAX", "The value of a field does not conform to the expected format.");
            for (Iterator<String> it = ps.fieldNames(); it.hasNext();) {
                if (!"paypal".equals(it.next()))
                    // Datos de tarjeta jamas por esta API: se pagan en la pagina alojada del nucleo (PCI).
                    throw PaypalException.unprocessable("/payment_source", "PAYMENT_SOURCE_NOT_SUPPORTED", "Only payment_source.paypal is supported; card data is entered on the hosted page.");
            }
            JsonNode pp = ps.get("paypal");
            if (pp != null && !pp.isObject()) throw PaypalException.invalid("/payment_source/paypal", "INVALID_PARAMETER_SYNTAX", "The value of a field does not conform to the expected format.");
            if (pp != null) { source = true; ctx = pp.get("experience_context"); ctxPath = "/payment_source/paypal/experience_context"; }
        }
        if (ctx == null || ctx.isNull()) { ctx = b.get("application_context"); ctxPath = "/application_context"; }
        if (ctx == null || !ctx.isObject()) throw PaypalException.invalid(ctxPath + "/return_url", "MISSING_REQUIRED_PARAMETER",
                "return_url is required in this lab (the hosted page redirects the buyer back to it).");
        enumField(ctx, "user_action", USER_ACTION, ctxPath); enumField(ctx, "shipping_preference", SHIPPING, ctxPath); enumField(ctx, "landing_page", LANDING, ctxPath);
        JsonNode bn = ctx.get("brand_name");
        if (bn != null && !bn.isNull() && (!bn.isTextual() || bn.asText().isEmpty() || bn.asText().length() > 127))
            throw PaypalException.invalid(ctxPath + "/brand_name", "INVALID_STRING_LENGTH", "The value of a field should be between 1 and 127 characters.");
        String ru = url(ctx, "return_url", ctxPath, true), cu = url(ctx, "cancel_url", ctxPath, false);
        return new Parsed(intent.asText(), refId, cur, minor, source, ru, cu);
    }
    private static String url(JsonNode ctx, String f, String path, boolean required) {
        JsonNode n = ctx.get(f);
        if (n == null || n.isNull()) {
            if (required) throw PaypalException.invalid(path + "/" + f, "MISSING_REQUIRED_PARAMETER", "return_url is required in this lab (the hosted page redirects the buyer back to it).");
            return null;
        }
        if (!n.isTextual() || n.asText().isBlank() || n.asText().length() > 2048)
            throw PaypalException.invalid(path + "/" + f, "INVALID_PARAMETER_SYNTAX", "The value of a field does not conform to the expected format.");
        return n.asText();
    }

    public Resp create(Merchant m, String requestId, String mockHdr, String prefer, String raw) {
        JsonNode b = parse(raw, true);
        checkRequestId(requestId);
        applyMock(mockCode(mockHdr), false);
        Parsed p = validate(b);
        String scope = "POST /v2/checkout/orders";
        String lockKey = requestId == null ? "n:" + Crypto.id("") : "c:" + m.id() + requestId;
        return locked(lockKey, () -> idem(m, scope, requestId, canonicalHash(b), () -> doCreate(m, p, prefer)));
    }

    private Resp doCreate(Merchant m, Parsed p, String prefer) {
        Map<String, Object> sess;
        try {
            sess = sessions.create(m, Crypto.id("pp_"), new SessionService.CreateReq(p.refId(), p.minor(), p.currency(), p.returnUrl(), p.cancelUrl())).body();
        } catch (ApiException e) {
            Events.log("paypal_order_rejected", "merchant_id", m.id(), "code", e.code);
            if (e.code.equals("invalid_return_url"))
                throw PaypalException.invalid("return_url/cancel_url", "INVALID_PARAMETER_VALUE", "The URL host is not registered for this merchant.");
            throw PaypalException.unprocessable("INVALID_REQUEST_FOR_ORDER", "The order could not be created.");
        }
        String sid = (String) sess.get("id");
        String id = uniqueId(PaypalResources.KIND_ORDER);
        Map<String, String> d = new LinkedHashMap<>();
        d.put("intent", p.intent()); d.put("currency", p.currency()); d.put("amount", String.valueOf(p.minor())); d.put("ref_id", p.refId());
        d.put("source", p.source() ? "1" : "0"); d.put("stage", "OPEN"); d.put("cap_ids", "");
        save(PaypalResources.KIND_ORDER, id, sid, m.id(), d);
        Events.log("paypal_order_created", "order_id", id, "session_id", sid, "merchant_id", m.id(), "intent", p.intent(), "amount", p.minor(), "currency", p.currency());
        Ref o = refs.find(P, PaypalResources.KIND_ORDER, id, m.id()).orElseThrow();
        Map<String, Object> full = view(o, m);
        Map<String, Object> body;
        if (rep(prefer, false)) body = full;
        else { body = new LinkedHashMap<>(); body.put("id", id); body.put("status", full.get("status")); body.put("links", full.get("links")); }
        return new Resp(201, body, sid);
    }

    // ------------------------------------------------------------------ consulta
    String statusOf(Map<String, String> d, SessionRow s, Map<String, String> authData, boolean hasCaptures) {
        String stage = d.getOrDefault("stage", "OPEN");
        if (!stage.equals("OPEN")) {
            if (authData != null && "VOIDED".equals(authData.get("status")) && !hasCaptures) return "VOIDED";
            return stage;
        }
        return switch (s.status()) {
            case "CREATED", "PENDING_AUTH" -> "1".equals(d.get("source")) ? "PAYER_ACTION_REQUIRED" : "CREATED";
            case "THREEDS_REQUIRED" -> "PAYER_ACTION_REQUIRED";   // desafio 3DS pendiente = accion del pagador
            case "APPROVED" -> "APPROVED";
            default -> "VOIDED";                                  // CANCELLED, EXPIRED, DECLINED, ERROR: la orden ya no es utilizable
        };
    }

    private List<String> capIds(Map<String, String> d) {
        String c = d.getOrDefault("cap_ids", "");
        return c.isEmpty() ? List.of() : List.of(c.split(","));
    }

    Map<String, Object> view(Ref o, Merchant m) {
        SessionRow s = sessions.find(o.sessionId(), m.id()).orElseThrow(() -> PaypalException.notFound());
        Map<String, String> d = o.data();
        Map<String, String> ad = d.get("auth_id") == null ? null : refs.find(P, PaypalResources.KIND_AUTH, d.get("auth_id"), m.id()).map(Ref::data).orElse(null);
        List<Map<String, Object>> caps = new ArrayList<>();
        for (String c : capIds(d)) refs.find(P, PaypalResources.KIND_CAPTURE, c, m.id()).ifPresent(r -> caps.add(res.capture(c, r.data(), o.ref())));
        String st = statusOf(d, s, ad, !caps.isEmpty());
        String url = ("CREATED".equals(st) || "PAYER_ACTION_REQUIRED".equals(st))
                ? props.publicBaseUrl() + "/checkout/" + s.id() + "?t=" + sessions.checkoutToken(s.id()) : null;
        return res.order(o, st, s.createdAt().toInstant(), url, caps, ad == null ? null : res.authorization(d.get("auth_id"), ad, o.ref()));
    }

    public Resp getOrder(Merchant m, String id, String mockHdr) {
        Ref o = own(PaypalResources.KIND_ORDER, id, m);
        applyMock(mockCode(mockHdr), false);
        return new Resp(200, view(o, m), o.sessionId());
    }

    // ------------------------------------------------------------------ capturar / autorizar orden
    public Resp captureOrder(Merchant m, String id, String requestId, String mockHdr, String prefer, String raw) { return orderAction(m, id, requestId, mockHdr, prefer, raw, true); }
    public Resp authorizeOrder(Merchant m, String id, String requestId, String mockHdr, String prefer, String raw) { return orderAction(m, id, requestId, mockHdr, prefer, raw, false); }

    private Resp orderAction(Merchant m, String id, String requestId, String mockHdr, String prefer, String raw, boolean capture) {
        Ref first = own(PaypalResources.KIND_ORDER, id, m);
        JsonNode b = parse(raw, false);
        checkRequestId(requestId);
        boolean pending = applyMock(mockCode(mockHdr), capture);
        JsonNode ps = b.get("payment_source");
        if (ps != null && !ps.isNull()) {
            if (!ps.isObject()) throw PaypalException.invalid("/payment_source", "INVALID_PARAMETER_SYNTAX", "The value of a field does not conform to the expected format.");
            for (Iterator<String> it = ps.fieldNames(); it.hasNext();)
                if (!"paypal".equals(it.next())) throw PaypalException.unprocessable("/payment_source", "PAYMENT_SOURCE_NOT_SUPPORTED", "Only payment_source.paypal is supported.");
        }
        String scope = "POST /v2/checkout/orders/" + id + (capture ? "/capture" : "/authorize");
        return locked(first.sessionId(), () -> idem(m, scope, requestId, canonicalHash(b), () -> doOrderAction(m, id, prefer, capture, pending)));
    }

    private Resp doOrderAction(Merchant m, String id, String prefer, boolean capture, boolean pending) {
        Ref o = own(PaypalResources.KIND_ORDER, id, m);          // relectura dentro del cerrojo
        Map<String, String> d = new LinkedHashMap<>(o.data());
        SessionRow s = sessions.find(o.sessionId(), m.id()).orElseThrow(() -> PaypalException.notFound());
        if (!d.get("intent").equals(capture ? "CAPTURE" : "AUTHORIZE"))
            throw PaypalException.unprocessable("ACTION_DOES_NOT_MATCH_INTENT", "Action does not match the intent.");
        if (!d.get("stage").equals("OPEN"))
            throw PaypalException.unprocessable(capture ? "ORDER_ALREADY_CAPTURED" : "ORDER_ALREADY_AUTHORIZED", capture ? "Order already captured. If 'intent=CAPTURE' only one capture per order is allowed." : "Order already authorized.");
        String st = statusOf(d, s, null, false);
        if (st.equals("PAYER_ACTION_REQUIRED"))
            throw PaypalException.unprocessable("PAYER_ACTION_REQUIRED", "Transaction cannot complete successfully, instruct the buyer to return to PayPal.");
        if (!st.equals("APPROVED"))
            throw PaypalException.unprocessable("ORDER_NOT_APPROVED", "Payer has not yet approved the Order for payment. Please redirect the payer to the 'rel':'approve' or 'payer-action' url.");
        long ts = now(); long minor = Long.parseLong(d.get("amount"));
        Map<String, String> pd = new LinkedHashMap<>();
        pd.put("order", id); pd.put("amount", String.valueOf(minor)); pd.put("currency", d.get("currency")); pd.put("ts", String.valueOf(ts));
        Map<String, Object> body;
        String pid;
        if (capture) {
            pid = uniqueId(PaypalResources.KIND_CAPTURE);
            pd.put("status", pending ? "PENDING" : "COMPLETED"); pd.put("refunded", "0"); pd.put("final", "true");
            save(PaypalResources.KIND_CAPTURE, pid, o.sessionId(), m.id(), pd);
            d.put("cap_ids", pid);
        } else {
            pid = uniqueId(PaypalResources.KIND_AUTH);
            pd.put("status", "CREATED"); pd.put("captured", "0");
            save(PaypalResources.KIND_AUTH, pid, o.sessionId(), m.id(), pd);
            d.put("auth_id", pid);
        }
        d.put("stage", "COMPLETED");
        save(PaypalResources.KIND_ORDER, id, o.sessionId(), m.id(), d);
        Ref fresh = new Ref(P, "order", id, o.sessionId(), m.id(), d);
        Map<String, Object> view = view(fresh, m);
        if (rep(prefer, true)) body = view;
        else { body = new LinkedHashMap<>(); body.put("id", id); body.put("status", view.get("status")); body.put("links", view.get("links")); }
        if (capture) {
            Map<String, Object> r = res.capture(pid, pd, id); r.put("supplementary_data", Map.of("related_ids", Map.of("order_id", id)));
            emit(m.id(), d, o.sessionId(), pending ? "PAYMENT.CAPTURE.PENDING" : "PAYMENT.CAPTURE.COMPLETED", "capture",
                    (pending ? "Payment pending for " : "Payment completed for ") + money(d), r);
            Events.log("paypal_order_captured", "order_id", id, "capture_id", pid, "merchant_id", m.id(), "status", pd.get("status"));
        } else {
            Map<String, Object> r = res.authorization(pid, pd, id); r.put("supplementary_data", Map.of("related_ids", Map.of("order_id", id)));
            emit(m.id(), d, o.sessionId(), "PAYMENT.AUTHORIZATION.CREATED", "authorization", "A payment authorization was created for " + money(d), r);
            Events.log("paypal_order_authorized", "order_id", id, "authorization_id", pid, "merchant_id", m.id());
        }
        return new Resp(201, body, o.sessionId());
    }

    // ------------------------------------------------------------------ Payments v2: autorizaciones
    public Resp getAuthorization(Merchant m, String id, String mockHdr) {
        Ref a = own(PaypalResources.KIND_AUTH, id, m);
        applyMock(mockCode(mockHdr), false);
        return new Resp(200, res.authorization(id, a.data(), a.data().get("order")), a.sessionId());
    }

    public Resp captureAuthorization(Merchant m, String id, String requestId, String mockHdr, String raw) {
        Ref first = own(PaypalResources.KIND_AUTH, id, m);
        JsonNode b = parse(raw, false);
        checkRequestId(requestId);
        boolean pending = applyMock(mockCode(mockHdr), true);
        String cur = first.data().get("currency");
        Long amt = null;
        JsonNode am = b.get("amount");
        if (am != null && !am.isNull()) {
            if (!am.isObject()) throw PaypalException.invalid("/amount", "INVALID_PARAMETER_SYNTAX", "The value of a field does not conform to the expected format.");
            String c = PaypalMoney.currency(am, "/amount");
            if (!c.equals(cur)) throw PaypalException.unprocessable("/amount/currency_code", "CURRENCY_MISMATCH", "Currency code of the capture must match the authorization.");
            amt = PaypalMoney.minor(am, "/amount");
        }
        JsonNode fc = b.get("final_capture");
        if (fc != null && !fc.isNull() && !fc.isBoolean()) throw PaypalException.invalid("/final_capture", "INVALID_PARAMETER_SYNTAX", "The value of a field does not conform to the expected format.");
        boolean fin = fc != null && fc.asBoolean(false);
        for (String f : new String[]{"invoice_id", "note_to_payer"}) {
            JsonNode n = b.get(f);
            if (n != null && !n.isNull() && (!n.isTextual() || n.asText().length() > 255))
                throw PaypalException.invalid("/" + f, "INVALID_STRING_MAX_LENGTH", "The value of a field exceeds the maximum length.");
        }
        final Long amount = amt;
        String scope = "POST /v2/payments/authorizations/" + id + "/capture";
        return locked(first.sessionId(), () -> idem(m, scope, requestId, canonicalHash(b), () -> doCaptureAuth(m, id, amount, fin, pending)));
    }

    private Resp doCaptureAuth(Merchant m, String id, Long amount, boolean fin, boolean pending) {
        Ref a = own(PaypalResources.KIND_AUTH, id, m);
        Map<String, String> ad = new LinkedHashMap<>(a.data());
        String st = ad.get("status");
        if (st.equals("VOIDED")) throw PaypalException.unprocessable("AUTHORIZATION_VOIDED", "The authorization has been voided.");
        if (st.equals("CAPTURED")) throw PaypalException.unprocessable("AUTHORIZATION_ALREADY_CAPTURED", "The authorization has already been fully captured.");
        long age = now() - Long.parseLong(ad.get("ts"));
        if (PaypalPolicy.phase(age) != PaypalPolicy.AuthPhase.HONORED && PaypalPolicy.phase(age) != PaypalPolicy.AuthPhase.VALID)
            throw PaypalException.unprocessable("AUTHORIZATION_EXPIRED", "The authorization is no longer capturable (valid 29 days).");
        long total = Long.parseLong(ad.get("amount")), captured = Long.parseLong(ad.get("captured")), remaining = total - captured;
        long amt = amount == null ? remaining : amount;
        if (amt > remaining) throw PaypalException.unprocessable("/amount/value", "AUTHORIZATION_AMOUNT_EXCEEDED", "Capture amount exceeds the remaining authorized amount.");
        String orderId = ad.get("order");
        Ref o = refs.find(P, PaypalResources.KIND_ORDER, orderId, m.id()).orElseThrow(PaypalException::notFound);
        Map<String, String> od = new LinkedHashMap<>(o.data());
        long ts = now();
        boolean fully = fin || captured + amt == total;
        String cid = uniqueId(PaypalResources.KIND_CAPTURE);
        Map<String, String> cd = new LinkedHashMap<>();
        cd.put("order", orderId); cd.put("auth", id); cd.put("amount", String.valueOf(amt)); cd.put("currency", ad.get("currency")); cd.put("ts", String.valueOf(ts));
        cd.put("status", pending ? "PENDING" : "COMPLETED"); cd.put("refunded", "0"); cd.put("final", String.valueOf(fully));
        save(PaypalResources.KIND_CAPTURE, cid, a.sessionId(), m.id(), cd);
        ad.put("captured", String.valueOf(captured + amt)); ad.put("status", fully ? "CAPTURED" : "PARTIALLY_CAPTURED"); ad.put("uts", String.valueOf(ts));
        save(PaypalResources.KIND_AUTH, id, a.sessionId(), m.id(), ad);
        String ids = od.getOrDefault("cap_ids", "");
        od.put("cap_ids", ids.isEmpty() ? cid : ids + "," + cid);
        od.put("stage", fully ? "COMPLETED" : "SAVED");   // SAVED: sigue en curso hasta una captura final
        save(PaypalResources.KIND_ORDER, orderId, a.sessionId(), m.id(), od);
        Map<String, Object> r = res.capture(cid, cd, orderId); r.put("supplementary_data", Map.of("related_ids", Map.of("order_id", orderId, "authorization_id", id)));
        emit(m.id(), od, a.sessionId(), pending ? "PAYMENT.CAPTURE.PENDING" : "PAYMENT.CAPTURE.COMPLETED", "capture", (pending ? "Payment pending for " : "Payment completed for ") + money(cd), r);
        Events.log("paypal_authorization_captured", "authorization_id", id, "capture_id", cid, "merchant_id", m.id(), "amount", amt);
        return new Resp(201, res.capture(cid, cd, orderId), a.sessionId());
    }

    public Resp voidAuthorization(Merchant m, String id, String requestId, String prefer) {
        Ref first = own(PaypalResources.KIND_AUTH, id, m);
        checkRequestId(requestId);
        return locked(first.sessionId(), () -> idem(m, "POST /v2/payments/authorizations/" + id + "/void", requestId, "void", () -> {
            Ref a = own(PaypalResources.KIND_AUTH, id, m);
            String st = a.data().get("status");
            if (st.equals("VOIDED")) throw PaypalException.unprocessable("PREVIOUSLY_VOIDED", "The authorization was already voided.");
            if (st.equals("CAPTURED")) throw PaypalException.unprocessable("AUTHORIZATION_ALREADY_CAPTURED", "You cannot void an authorized payment that has been fully captured.");
            voidNow(m.id(), a);
            Ref n = refs.find(P, PaypalResources.KIND_AUTH, id, m.id()).orElseThrow();
            return rep(prefer, false) ? new Resp(200, res.authorization(id, n.data(), n.data().get("order")), a.sessionId()) : new Resp(204, null, a.sessionId());
        }));
    }

    /** Anula (VOIDED) y emite PAYMENT.AUTHORIZATION.VOIDED. Usado por la API y por la expiracion a los 30 dias. */
    private void voidNow(String merchantId, Ref a) {
        Map<String, String> ad = new LinkedHashMap<>(a.data());
        ad.put("status", "VOIDED"); ad.put("uts", String.valueOf(now()));
        save(PaypalResources.KIND_AUTH, a.ref(), a.sessionId(), merchantId, ad);
        refs.find(P, PaypalResources.KIND_ORDER, ad.get("order"), merchantId).ifPresent(o ->
            emit(merchantId, o.data(), a.sessionId(), "PAYMENT.AUTHORIZATION.VOIDED", "authorization", "A payment authorization was voided for " + money(ad),
                    withRelated(res.authorization(a.ref(), ad, ad.get("order")), ad.get("order"))));
        Events.log("paypal_authorization_voided", "authorization_id", a.ref(), "merchant_id", merchantId);
    }
    private static Map<String, Object> withRelated(Map<String, Object> r, String orderId) { r.put("supplementary_data", Map.of("related_ids", Map.of("order_id", orderId))); return r; }

    // ------------------------------------------------------------------ Payments v2: capturas y reembolsos
    public Resp getCapture(Merchant m, String id, String mockHdr) {
        Ref c = own(PaypalResources.KIND_CAPTURE, id, m);
        applyMock(mockCode(mockHdr), false);
        return new Resp(200, res.capture(id, c.data(), c.data().get("order")), c.sessionId());
    }
    public Resp getRefund(Merchant m, String id) {
        Ref r = own(PaypalResources.KIND_REFUND, id, m);
        return new Resp(200, res.refund(id, r.data()), r.sessionId());
    }

    public Resp refundCapture(Merchant m, String id, String requestId, String mockHdr, String raw) {
        Ref first = own(PaypalResources.KIND_CAPTURE, id, m);
        JsonNode b = parse(raw, false);
        checkRequestId(requestId);
        applyMock(mockCode(mockHdr), false);
        Long amt = null;
        JsonNode am = b.get("amount");
        if (am != null && !am.isNull()) {
            if (!am.isObject()) throw PaypalException.invalid("/amount", "INVALID_PARAMETER_SYNTAX", "The value of a field does not conform to the expected format.");
            String c = PaypalMoney.currency(am, "/amount");
            if (!c.equals(first.data().get("currency"))) throw PaypalException.unprocessable("/amount/currency_code", "CURRENCY_MISMATCH", "Refund currency must match the capture.");
            amt = PaypalMoney.minor(am, "/amount");
        }
        final Long amount = amt;
        return locked(first.sessionId(), () -> idem(m, "POST /v2/payments/captures/" + id + "/refund", requestId, canonicalHash(b), () -> {
            Ref c = own(PaypalResources.KIND_CAPTURE, id, m);
            Map<String, String> cd = new LinkedHashMap<>(c.data());
            String st = cd.get("status");
            if (st.equals("REFUNDED")) throw PaypalException.unprocessable("CAPTURE_FULLY_REFUNDED", "The capture has already been fully refunded.");
            if (!st.equals("COMPLETED") && !st.equals("PARTIALLY_REFUNDED")) throw PaypalException.unprocessable("INVALID_CAPTURE_STATUS", "Only COMPLETED captures can be refunded.");
            long total = Long.parseLong(cd.get("amount")), refunded = Long.parseLong(cd.get("refunded")), left = total - refunded;
            long a = amount == null ? left : amount;
            if (a > left) throw PaypalException.unprocessable("/amount/value", "REFUND_AMOUNT_EXCEEDED", "Refund amount exceeds the refundable balance of the capture.");
            long ts = now();
            String rid = uniqueId(PaypalResources.KIND_REFUND);
            Map<String, String> rd = new LinkedHashMap<>();
            rd.put("capture", id); rd.put("amount", String.valueOf(a)); rd.put("currency", cd.get("currency")); rd.put("ts", String.valueOf(ts));
            save(PaypalResources.KIND_REFUND, rid, c.sessionId(), m.id(), rd);
            cd.put("refunded", String.valueOf(refunded + a)); cd.put("status", refunded + a == total ? "REFUNDED" : "PARTIALLY_REFUNDED"); cd.put("uts", String.valueOf(ts));
            save(PaypalResources.KIND_CAPTURE, id, c.sessionId(), m.id(), cd);
            Ref o = refs.find(P, PaypalResources.KIND_ORDER, cd.get("order"), m.id()).orElseThrow(PaypalException::notFound);
            emit(m.id(), o.data(), c.sessionId(), "PAYMENT.CAPTURE.REFUNDED", "refund", "A " + "$ " + PaypalMoney.fmt(a) + " " + cd.get("currency") + " capture payment was refunded", res.refund(rid, rd));
            Events.log("paypal_capture_refunded", "capture_id", id, "refund_id", rid, "merchant_id", m.id(), "amount", a);
            return new Resp(201, res.refund(rid, rd), c.sessionId());
        }));
    }

    // ------------------------------------------------------------------ mantenimiento
    /** Completa capturas PENDING tras PAYPAL_PENDING_CAPTURE_SECONDS, anula autorizaciones a los 30 dias y limpia idempotencia vencida. */
    @Scheduled(fixedDelay = 10_000)
    public void maintenance() {
        try { sweepPending(); sweepAuthorizations(); sweepIdem(); }
        catch (RuntimeException e) { Events.log("paypal_maintenance_error", "type", e.getClass().getSimpleName()); }
    }

    void sweepPending() {
        for (Ref c : candidates("capture", "%\"status\":\"PENDING\"%")) {
            if (now() - Long.parseLong(c.data().get("ts")) < pendingSeconds) continue;
            locked(c.sessionId(), () -> {
                Ref cur = refs.find(P, PaypalResources.KIND_CAPTURE, c.ref(), c.merchantId()).orElse(null);
                if (cur == null || !"PENDING".equals(cur.data().get("status"))) return null;
                Map<String, String> cd = new LinkedHashMap<>(cur.data());
                cd.put("status", "COMPLETED"); cd.put("uts", String.valueOf(now()));
                save(PaypalResources.KIND_CAPTURE, c.ref(), c.sessionId(), c.merchantId(), cd);
                refs.find(P, PaypalResources.KIND_ORDER, cd.get("order"), c.merchantId()).ifPresent(o -> emit(c.merchantId(), o.data(), c.sessionId(),
                        "PAYMENT.CAPTURE.COMPLETED", "capture", "Payment completed for " + money(cd), withRelated(res.capture(c.ref(), cd, cd.get("order")), cd.get("order"))));
                Events.log("paypal_capture_completed", "capture_id", c.ref(), "merchant_id", c.merchantId());
                return null;
            });
        }
    }

    void sweepAuthorizations() {
        List<Ref> all = new ArrayList<>(candidates("authorization", "%\"status\":\"CREATED\"%"));
        all.addAll(candidates("authorization", "%\"status\":\"PARTIALLY_CAPTURED\"%"));
        for (Ref a : all) {
            if (PaypalPolicy.phase(now() - Long.parseLong(a.data().get("ts"))) != PaypalPolicy.AuthPhase.VOID_DUE) continue;
            locked(a.sessionId(), () -> {
                Ref cur = refs.find(P, PaypalResources.KIND_AUTH, a.ref(), a.merchantId()).orElse(null);
                if (cur != null && (cur.data().get("status").equals("CREATED") || cur.data().get("status").equals("PARTIALLY_CAPTURED"))) voidNow(a.merchantId(), cur);
                return null;
            });
        }
    }

    void sweepIdem() {
        db.sql("DELETE FROM provider_refs WHERE profile=? AND kind=? AND created_at < now() - (? * interval '1 second')")
          .params(P, PaypalResources.KIND_IDEM, PaypalPolicy.IDEM_RETENTION_SECONDS).update();
    }

    private List<Ref> candidates(String kind, String like) {
        return db.sql("SELECT ref, session_id, merchant_id, data FROM provider_refs WHERE profile=? AND kind=? AND data LIKE ? LIMIT 200")
                .params(P, kind, like).query((rs, i) -> rs.getString(1) + "\u0001" + rs.getString(2) + "\u0001" + rs.getString(3)).list().stream()
                .map(x -> x.split("\u0001")).map(x -> refs.find(P, kind, x[0], x[2]).orElse(null)).filter(Objects::nonNull).toList();
    }
}
