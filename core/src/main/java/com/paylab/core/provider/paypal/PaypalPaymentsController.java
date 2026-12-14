package com.paylab.core.provider.paypal;

import jakarta.servlet.http.HttpServletRequest;
import java.util.Map;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

/** Payments v2 (captura/anulacion de autorizaciones, capturas y reembolsos) bajo /paypal/v2/payments. */
@RestController
@RequestMapping("/paypal/v2/payments")
public class PaypalPaymentsController {
    private final PaypalAuth auth; private final PaypalOrders orders;
    public PaypalPaymentsController(PaypalAuth a, PaypalOrders o) { auth = a; orders = o; }

    @GetMapping("/authorizations/{id}")
    ResponseEntity<Map<String, Object>> getAuth(HttpServletRequest req, @PathVariable String id, @RequestHeader(value = "PayPal-Mock-Response", required = false) String mock) {
        return PaypalOrdersController.out(orders.getAuthorization(auth.bearer(req), id, mock));
    }
    @PostMapping("/authorizations/{id}/capture")
    ResponseEntity<Map<String, Object>> captureAuth(HttpServletRequest req, @PathVariable String id, @RequestHeader(value = "PayPal-Request-Id", required = false) String rid,
            @RequestHeader(value = "PayPal-Mock-Response", required = false) String mock, @RequestBody(required = false) String raw) {
        return PaypalOrdersController.out(orders.captureAuthorization(auth.bearer(req), id, rid, mock, raw));
    }
    @PostMapping("/authorizations/{id}/void")
    ResponseEntity<Map<String, Object>> voidAuth(HttpServletRequest req, @PathVariable String id, @RequestHeader(value = "PayPal-Request-Id", required = false) String rid,
            @RequestHeader(value = "Prefer", required = false) String prefer) {
        return PaypalOrdersController.out(orders.voidAuthorization(auth.bearer(req), id, rid, prefer));
    }
    @GetMapping("/captures/{id}")
    ResponseEntity<Map<String, Object>> getCapture(HttpServletRequest req, @PathVariable String id, @RequestHeader(value = "PayPal-Mock-Response", required = false) String mock) {
        return PaypalOrdersController.out(orders.getCapture(auth.bearer(req), id, mock));
    }
    @PostMapping("/captures/{id}/refund")
    ResponseEntity<Map<String, Object>> refund(HttpServletRequest req, @PathVariable String id, @RequestHeader(value = "PayPal-Request-Id", required = false) String rid,
            @RequestHeader(value = "PayPal-Mock-Response", required = false) String mock, @RequestBody(required = false) String raw) {
        return PaypalOrdersController.out(orders.refundCapture(auth.bearer(req), id, rid, mock, raw));
    }
    @GetMapping("/refunds/{id}")
    ResponseEntity<Map<String, Object>> getRefund(HttpServletRequest req, @PathVariable String id) {
        return PaypalOrdersController.out(orders.getRefund(auth.bearer(req), id));
    }
}
