package com.paylab.core.provider.mercadopago;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.paylab.core.merchant.Merchant;
import com.paylab.core.security.LabRequestFilter;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

/** Rutas reales de Mercado Pago detras del prefijo /mercadopago. Autenticacion Bearer antes de leer el cuerpo. */
@RestController
@RequestMapping("/mercadopago")
public class MercadoPagoController {
    private final MpAuth auth; private final MpService svc; private final ObjectMapper om;
    MercadoPagoController(MpAuth a, MpService s, ObjectMapper om) { auth = a; svc = s; this.om = om; }

    private JsonNode body(String raw) {
        try {
            JsonNode n = raw == null || raw.isBlank() ? null : om.readTree(raw);
            if (n == null || !n.isObject()) throw new IllegalArgumentException();
            return n;
        } catch (Exception e) { throw MpException.bad("bad_request", "Body is empty or malformed", 1); }
    }
    private static ResponseEntity<Object> ok(int status, Object b) { return ResponseEntity.status(status).contentType(MediaType.APPLICATION_JSON).body(b); }

    @PostMapping("/checkout/preferences")
    ResponseEntity<Object> createPreference(HttpServletRequest req, @RequestBody(required = false) String raw) {
        Merchant m = auth.bearer(req);
        var r = svc.createPreference(m, body(raw));
        return ok(r.status(), r.body());
    }

    @GetMapping("/checkout/preferences/{id}")
    ResponseEntity<Object> getPreference(HttpServletRequest req, @PathVariable String id) {
        return ok(200, svc.getPreference(auth.bearer(req), id));
    }

    @GetMapping("/v1/payments/{id}")
    ResponseEntity<Object> getPayment(HttpServletRequest req, @PathVariable String id) {
        return ok(200, svc.getPayment(auth.bearer(req), id));
    }

    @PutMapping("/v1/payments/{id}")
    ResponseEntity<Object> updatePayment(HttpServletRequest req, @PathVariable String id, @RequestBody(required = false) String raw) {
        Merchant m = auth.bearer(req);
        return ok(200, svc.cancelPayment(m, id, body(raw)));
    }

    @PostMapping("/v1/payments")
    ResponseEntity<Object> createPayment(HttpServletRequest req, @RequestBody(required = false) String raw,
                                         @RequestHeader(value = "X-Idempotency-Key", required = false) String idem) {
        Merchant m = auth.bearer(req);
        if (idem == null || idem.isBlank()) throw MpException.bad("bad_request", "Header X-Idempotency-Key can't be null", 4292);
        if (!MpService.IDEM.matcher(idem).matches()) throw MpException.bad("bad_request", "Header X-Idempotency-Key is invalid", 4292);
        var r = svc.createPayment(m, idem, body(raw), LabRequestFilter.clientIp(req), req.getHeader("User-Agent"));
        return ok(r.status(), r.body());
    }

    /** Equivalente de laboratorio de POST /v1/card_tokens?public_key=... (el PAN va directo a la boveda). */
    @PostMapping("/v1/card_tokens")
    ResponseEntity<Object> createCardToken(HttpServletRequest req, @RequestParam(name = "public_key", required = false) String publicKey,
                                           @RequestBody(required = false) String raw) {
        Merchant m = auth.publicKey(req, publicKey);
        var r = svc.createCardToken(m, body(raw));
        return ok(r.status(), r.body());
    }
}
