package com.paylab.core.provider.wompi;

import com.fasterxml.jackson.databind.JsonNode;
import jakarta.servlet.http.HttpServletRequest;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

/**
 * API del perfil wompi, version emulada: Wompi Colombia v1 segun docs.wompi.co (consultada 2026-12-14). Base /wompi/v1.
 * GET /merchants/:public_key se retiro el 2026-10-31 (doc oficial): NO existe; solo GET /merchants/info.
 */
@RestController
@RequestMapping("/wompi/v1")
public class WompiApiController {
    private static final Pattern TX_ID = Pattern.compile("[0-9A-Za-z-]{1,40}");
    private final WompiAuth auth; private final WompiTransactions tx;
    public WompiApiController(WompiAuth a, WompiTransactions t) { auth = a; tx = t; }

    @GetMapping("/merchants/info")
    Map<String, Object> info(HttpServletRequest req, @RequestHeader(value = "x-merchant-public-key", required = false) String key) {
        return tx.merchantInfo(auth.publicKey(req, key));
    }

    /** Lista de bancos PSE (llave publica como Bearer). Solo los dos codigos publicados para sandbox: 1 aprueba, 2 rechaza. */
    @GetMapping("/pse/financial_institutions")
    Map<String, Object> banks(HttpServletRequest req, @RequestHeader(value = "Authorization", required = false) String h) {
        auth.publicKey(req, h != null && h.startsWith("Bearer ") ? h.substring(7).trim() : null);
        return Map.of("data", List.of(
                Map.of("financial_institution_code", "1", "financial_institution_name", "Banco que aprueba"),
                Map.of("financial_institution_code", "2", "financial_institution_name", "Banco que rechaza")));
    }

    @PostMapping(value = "/transactions", consumes = "application/json")
    ResponseEntity<Map<String, Object>> create(HttpServletRequest req, @RequestBody JsonNode body) {
        var c = auth.privateKey(req, false);
        return ResponseEntity.status(201).body(tx.create(c, body));
    }

    /** Solo llave privada (doc oficial: sin autenticacion o con pub_* => 404). */
    @GetMapping("/transactions/{id}")
    Map<String, Object> get(HttpServletRequest req, @PathVariable String id) {
        var c = auth.privateKey(req, true);
        if (!TX_ID.matcher(id).matches()) throw WompiError.notFound();
        return tx.get(c, id);
    }
}
