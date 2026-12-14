package com.paylab.core.provider.transbank;

import com.paylab.core.merchant.Merchant;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Map;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

/**
 * API REST de Webpay Plus v1.2 [REF]: rutas bajo /transbank/rswebpaytransaction/api/webpay/v1.2/transactions.
 * Se autentica ANTES de leer/validar el cuerpo (por eso el cuerpo llega como bytes y se parsea en el servicio).
 */
@RestController
@RequestMapping(value = "/transbank/rswebpaytransaction/api/webpay/v1.2/transactions", produces = MediaType.APPLICATION_JSON_VALUE)
public class TransbankApiController {
    private final TransbankAuth auth; private final TransbankService svc;
    public TransbankApiController(TransbankAuth auth, TransbankService svc) { this.auth = auth; this.svc = svc; }

    private static ResponseEntity<Map<String, Object>> ok(Map<String, Object> b) { return ResponseEntity.ok(b); }

    @PostMapping
    ResponseEntity<Map<String, Object>> create(HttpServletRequest req, @RequestBody(required = false) byte[] body) {
        Merchant m = auth.authenticate(req);
        return ok(svc.create(m, body, req.getContentType()));
    }
    @PutMapping("/{token}")
    ResponseEntity<Map<String, Object>> commit(HttpServletRequest req, @PathVariable String token) {
        Merchant m = auth.authenticate(req);
        return ok(svc.commit(m, token));
    }
    @GetMapping("/{token}")
    ResponseEntity<Map<String, Object>> status(HttpServletRequest req, @PathVariable String token) {
        Merchant m = auth.authenticate(req);
        return ok(svc.status(m, token));
    }
    @PostMapping("/{token}/refunds")
    ResponseEntity<Map<String, Object>> refund(HttpServletRequest req, @PathVariable String token, @RequestBody(required = false) byte[] body) {
        Merchant m = auth.authenticate(req);
        return ok(svc.refund(m, token, body, req.getContentType()));
    }
    @PutMapping("/{token}/capture")
    ResponseEntity<Map<String, Object>> capture(HttpServletRequest req, @PathVariable String token, @RequestBody(required = false) byte[] body) {
        Merchant m = auth.authenticate(req);
        return ok(svc.capture(m, token, body, req.getContentType()));
    }
}
