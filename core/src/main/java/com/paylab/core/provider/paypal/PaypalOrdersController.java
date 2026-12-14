package com.paylab.core.provider.paypal;

import com.paylab.core.merchant.Merchant;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Map;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

/** Orders v2 bajo /paypal/v2/checkout/orders (autenticacion Bearer del perfil). */
@RestController
@RequestMapping("/paypal/v2/checkout/orders")
public class PaypalOrdersController {
    private final PaypalAuth auth; private final PaypalOrders orders;
    public PaypalOrdersController(PaypalAuth a, PaypalOrders o) { auth = a; orders = o; }

    static ResponseEntity<Map<String, Object>> out(PaypalOrders.Resp r) {
        var b = ResponseEntity.status(r.status()).header("PayPal-Debug-Id", PaypalAdvice.debugId());
        if (r.body() == null) return b.build();
        return b.contentType(MediaType.APPLICATION_JSON).body(r.body());
    }

    @PostMapping
    ResponseEntity<Map<String, Object>> create(HttpServletRequest req, @RequestHeader(value = "PayPal-Request-Id", required = false) String rid,
            @RequestHeader(value = "PayPal-Mock-Response", required = false) String mock, @RequestHeader(value = "Prefer", required = false) String prefer,
            @RequestBody(required = false) String raw) {
        Merchant m = auth.bearer(req);
        return out(orders.create(m, rid, mock, prefer, raw));
    }

    @GetMapping("/{id}")
    ResponseEntity<Map<String, Object>> get(HttpServletRequest req, @PathVariable String id, @RequestHeader(value = "PayPal-Mock-Response", required = false) String mock) {
        return out(orders.getOrder(auth.bearer(req), id, mock));
    }

    @PostMapping("/{id}/capture")
    ResponseEntity<Map<String, Object>> capture(HttpServletRequest req, @PathVariable String id, @RequestHeader(value = "PayPal-Request-Id", required = false) String rid,
            @RequestHeader(value = "PayPal-Mock-Response", required = false) String mock, @RequestHeader(value = "Prefer", required = false) String prefer,
            @RequestBody(required = false) String raw) {
        return out(orders.captureOrder(auth.bearer(req), id, rid, mock, prefer, raw));
    }

    @PostMapping("/{id}/authorize")
    ResponseEntity<Map<String, Object>> authorize(HttpServletRequest req, @PathVariable String id, @RequestHeader(value = "PayPal-Request-Id", required = false) String rid,
            @RequestHeader(value = "PayPal-Mock-Response", required = false) String mock, @RequestHeader(value = "Prefer", required = false) String prefer,
            @RequestBody(required = false) String raw) {
        return out(orders.authorizeOrder(auth.bearer(req), id, rid, mock, prefer, raw));
    }
}
