package com.paylab.core.provider.stripe;

import com.paylab.core.config.Props;
import com.paylab.core.merchant.Merchant;
import com.paylab.core.obs.Events;
import com.paylab.core.provider.ProviderRefs;
import com.paylab.core.session.SessionService;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import org.slf4j.MDC;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

/** API de Stripe bajo {@code /stripe/v1} (cuerpos form-urlencoded, respuestas JSON con la forma de los objetos de Stripe). */
@RestController
public class StripeController {
    private static final Pattern CS = Pattern.compile("cs_test_[A-Za-z0-9]{20,100}"), PI = Pattern.compile("pi_[A-Za-z0-9]{10,64}");
    private final StripeAuth auth; private final StripeService svc; private final StripeViews views; private final SessionService sessions; private final Props props;
    public StripeController(StripeAuth a, StripeService s, StripeViews v, SessionService ss, Props p) { auth = a; svc = s; views = v; sessions = ss; props = p; }

    @PostMapping("/stripe/v1/checkout/sessions")
    ResponseEntity<String> create(HttpServletRequest req) throws IOException {
        StripeAuth.Ctx c = begin(req); c.requireWrite();
        Map<String, Object> params = body(req);
        return out(svc.createSession(c.merchant(), params, idemKey(req)), idemKey(req));
    }

    @PostMapping("/stripe/v1/checkout/sessions/{id}/expire")
    ResponseEntity<String> expire(HttpServletRequest req, @PathVariable String id) throws IOException {
        StripeAuth.Ctx c = begin(req); c.requireWrite();
        Map<String, Object> params = body(req);
        if (!params.isEmpty()) throw StripeError.unknownParam(params.keySet().iterator().next());
        if (!CS.matcher(id).matches()) throw StripeError.noSuch("checkout.session", id);
        return out(svc.expireSession(c.merchant(), id, idemKey(req)), idemKey(req));
    }

    @GetMapping("/stripe/v1/checkout/sessions/{id}")
    ResponseEntity<String> retrieve(HttpServletRequest req, @PathVariable String id) {
        StripeAuth.Ctx c = begin(req); c.requireRead();
        Map<String, Object> q = StripeForm.parse(req.getQueryString());
        boolean expand = false;
        for (var e : q.entrySet()) {
            if (!e.getKey().equals("expand") || !(e.getValue() instanceof Map<?, ?> m)) throw StripeError.unknownParam(e.getKey());
            for (Object v : m.values()) {
                if ("line_items".equals(v)) expand = true;
                else throw StripeError.invalid("This property cannot be expanded (" + StripeError.safe(String.valueOf(v)) + ").", "expand");
            }
        }
        if (!CS.matcher(id).matches()) throw StripeError.noSuch("checkout.session", id);
        Merchant m = c.merchant();
        ProviderRefs.Ref cs = svc.lookup(m, "cs", id, "checkout.session");
        var row = svc.row(m, cs);
        var pi = refs(row.id(), "pi");
        Events.log("session_queried", "profile", "stripe", "session_id", row.id(), "checkout_session", id);
        return json(200, StripeJson.write(views.session(row.status(), row, cs, pi, checkoutUrl(row), expand)), null);
    }

    @GetMapping("/stripe/v1/payment_intents/{id}")
    ResponseEntity<String> paymentIntent(HttpServletRequest req, @PathVariable String id) {
        StripeAuth.Ctx c = begin(req);
        Map<String, Object> q = StripeForm.parse(req.getQueryString());
        for (String k : q.keySet()) if (!k.equals("client_secret")) throw StripeError.unknownParam(k);
        if (!PI.matcher(id).matches()) throw StripeError.noSuch("payment_intent", id);
        Merchant m = c.merchant();
        ProviderRefs.Ref pi;
        if (c.keyType().equals("pk")) {
            // Clave publicable: solo con el client_secret del propio PaymentIntent (uso en el front).
            pi = svc.lookup(m, "pi", id, "payment_intent");
            String given = q.get("client_secret") instanceof String s ? s : "";
            String secret = views.secretOf(pi);
            if (!com.paylab.core.util.Crypto.ctEquals(secret, given)) {
                Events.log("auth_failed", "profile", "stripe", "path", req.getRequestURI(), "reason", "bad_client_secret");
                throw new StripeError(401, "invalid_request_error", null,
                        "The client_secret provided does not match any associated PaymentIntent on this account. Provide the client_secret associated with this PaymentIntent.", "client_secret");
            }
        } else {
            if (q.containsKey("client_secret")) throw StripeError.unknownParam("client_secret");
            c.requireRead();
            pi = svc.lookup(m, "pi", id, "payment_intent");
        }
        var row = svc.row(m, pi);
        var cs = refs(row.id(), "cs");
        String threeDs = row.status().equals("THREEDS_REQUIRED")
                ? props.publicBaseUrl() + "/checkout/" + row.id() + "/3ds?t=" + sessions.checkoutToken(row.id()) : null;
        Events.log("session_queried", "profile", "stripe", "session_id", row.id(), "payment_intent", id);
        return json(200, StripeJson.write(views.paymentIntent(row.status(), row, cs, pi, threeDs, true)), null);
    }

    /** Cualquier otra ruta: 404 con el formato de Stripe (tras autenticar, para no revelar rutas a anonimos). */
    @RequestMapping("/stripe/**")
    ResponseEntity<String> unknown(HttpServletRequest req) {
        begin(req);
        String path = req.getRequestURI().substring("/stripe".length());
        throw new StripeError(404, "invalid_request_error", null, "Unrecognized request URL (" + req.getMethod() + ": " + StripeError.safe(path)
                + "). Please see https://stripe.com/docs or we can help at https://support.stripe.com/.", null);
    }

    // ---- utilidades ----
    private StripeAuth.Ctx begin(HttpServletRequest req) {
        StripeAuth.checkVersion(req);
        return auth.authenticate(req);
    }
    private ProviderRefs.Ref refs(String sessionId, String kind) { return svc.byTarget(sessionId, kind); }
    private String checkoutUrl(com.paylab.core.session.SessionRow row) {
        return List.of("CREATED", "PENDING_AUTH").contains(row.status()) || row.status().equals("THREEDS_REQUIRED")
                ? props.publicBaseUrl() + "/checkout/" + row.id() + "?t=" + sessions.checkoutToken(row.id()) : null;
    }
    private static String idemKey(HttpServletRequest req) {
        String k = req.getHeader("Idempotency-Key");
        if (k == null) return null;
        if (k.isBlank()) throw StripeError.invalid("Idempotency keys cannot be empty.", null);
        if (k.length() > 255) throw StripeError.invalid("Keys for idempotent requests can only be up to 255 characters.", null);
        for (int i = 0; i < k.length(); i++) if (k.charAt(i) < 0x21 || k.charAt(i) > 0x7e) throw StripeError.invalid("Idempotency keys can only contain visible ASCII characters.", null);
        return k;
    }
    private static Map<String, Object> body(HttpServletRequest req) throws IOException {
        if (req.getQueryString() != null) throw StripeError.invalid("Parameters must be sent in the request body for POST requests.", null);
        byte[] raw = req.getInputStream().readNBytes(StripeForm.MAX_BYTES + 1);
        if (raw.length > StripeForm.MAX_BYTES) throw StripeError.invalid("The request body is too large.", null);
        if (raw.length > 0) {
            String ct = req.getContentType();
            if (ct == null || !MediaType.valueOf(ct.contains(";") ? ct.substring(0, ct.indexOf(';')) : ct).equalsTypeAndSubtype(MediaType.APPLICATION_FORM_URLENCODED))
                throw StripeError.invalid("Content-Type must be application/x-www-form-urlencoded.", null);
        }
        return StripeForm.parse(new String(raw, StandardCharsets.UTF_8));
    }
    private static ResponseEntity<String> out(StripeTx.Out o, String idem) {
        HttpHeaders h = new HttpHeaders();
        if (idem != null) { h.set("Idempotency-Key", idem); if (o.replayed()) h.set("Idempotent-Replayed", "true"); }
        return json(o.status(), o.body(), h);
    }
    static ResponseEntity<String> json(int status, String body, HttpHeaders extra) {
        HttpHeaders h = new HttpHeaders();
        if (extra != null) h.putAll(extra);
        h.setContentType(MediaType.APPLICATION_JSON);
        h.set("Stripe-Version", StripeAuth.API_VERSION);
        String rid = MDC.get("trace_id"); if (rid != null) h.set("Request-Id", rid);
        return new ResponseEntity<>(body, h, status);
    }
}
