package com.paylab.core.admin;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

/** Vistas de solo lectura para el panel. Datos enmascarados: solo BIN y ultimos 4; nunca PAN, tokens ni secretos. */
@RestController
@RequestMapping("/admin")
public class AdminController {
    private static final Set<String> STATUSES = Set.of("CREATED", "PENDING_AUTH", "THREEDS_REQUIRED", "APPROVED", "DECLINED", "EXPIRED", "CANCELLED", "ERROR");
    private final JdbcClient db;
    public AdminController(JdbcClient db) { this.db = db; }
    private static int limit(int l) { if (l < 1 || l > 200) throw new ResponseStatusException(org.springframework.http.HttpStatus.BAD_REQUEST, "limit"); return l; }

    @GetMapping("/payments")
    List<Map<String, Object>> payments(@RequestParam(defaultValue = "50") int limit, @RequestParam(required = false) String status) {
        if (status != null && !STATUSES.contains(status)) throw new ResponseStatusException(org.springframework.http.HttpStatus.BAD_REQUEST, "status");
        return db.sql("""
            SELECT s.id, m.name AS merchant, m.profile, s.reference, s.amount, s.currency, s.status, s.created_at,
                   a.brand, a.bin, a.last4, a.three_ds, a.response_code
            FROM payment_sessions s JOIN merchants m ON m.id = s.merchant_id
            LEFT JOIN LATERAL (SELECT brand, bin, last4, three_ds, response_code FROM payment_attempts
                               WHERE session_id = s.id AND token IS NOT NULL ORDER BY created_at DESC LIMIT 1) a ON true
            WHERE (?::text IS NULL OR s.status = ?) ORDER BY s.created_at DESC LIMIT ?""")
            .params(status, status, limit(limit)).query().listOfRows();
    }
    /** Resumen por pasarela: comercios (solo nombre), pagos y ultimo pago. Nunca claves ni configuracion del perfil. */
    @GetMapping("/gateways")
    List<Map<String, Object>> gateways() {
        Map<String, Map<String, Object>> by = new LinkedHashMap<>();
        db.sql("SELECT name, profile FROM merchants ORDER BY profile, name").query().listOfRows().forEach(r -> {
            Map<String, Object> g = by.computeIfAbsent(String.valueOf(r.get("profile")), k -> newGateway(k));
            @SuppressWarnings("unchecked") List<String> names = (List<String>) g.get("merchants");
            names.add(String.valueOf(r.get("name")));
        });
        db.sql("""
            SELECT m.profile, count(*) AS payments,
                   count(*) FILTER (WHERE s.status = 'APPROVED') AS approved,
                   count(*) FILTER (WHERE s.status = 'DECLINED') AS declined,
                   max(s.created_at) AS last_payment
            FROM payment_sessions s JOIN merchants m ON m.id = s.merchant_id GROUP BY m.profile""").query().listOfRows().forEach(r -> {
            Map<String, Object> g = by.computeIfAbsent(String.valueOf(r.get("profile")), k -> newGateway(k));
            g.put("payments", r.get("payments")); g.put("approved", r.get("approved"));
            g.put("declined", r.get("declined")); g.put("last_payment", r.get("last_payment"));
        });
        return List.copyOf(by.values());
    }
    private static Map<String, Object> newGateway(String profile) {
        Map<String, Object> g = new LinkedHashMap<>();
        g.put("profile", profile); g.put("merchants", new java.util.ArrayList<String>());
        g.put("payments", 0L); g.put("approved", 0L); g.put("declined", 0L); g.put("last_payment", null);
        return g;
    }
    @GetMapping("/webhooks")
    List<Map<String, Object>> webhooks(@RequestParam(defaultValue = "50") int limit) {
        return db.sql("SELECT id, type, session_id, profile, status, attempts, last_http, created_at FROM webhook_events ORDER BY created_at DESC LIMIT ?")
                .param(limit(limit)).query().listOfRows();
    }
    @GetMapping("/fraud")
    List<Map<String, Object>> fraud(@RequestParam(defaultValue = "50") int limit) {
        return db.sql("SELECT id, session_id, src_ip, rule, action, created_at FROM fraud_decisions ORDER BY created_at DESC LIMIT ?")
                .param(limit(limit)).query().listOfRows();
    }
    @GetMapping("/stats")
    Map<String, Object> stats() {
        Map<String, Object> out = new LinkedHashMap<>();
        Map<String, Object> st = new LinkedHashMap<>();
        db.sql("SELECT status, count(*) c FROM payment_sessions GROUP BY status").query().listOfRows().forEach(r -> st.put((String) r.get("status"), r.get("c")));
        out.put("sessions_by_status", st);
        long ap = ((Number) st.getOrDefault("APPROVED", 0L)).longValue(), dc = ((Number) st.getOrDefault("DECLINED", 0L)).longValue();
        out.put("approval_rate", ap + dc == 0 ? null : (double) ap / (ap + dc));
        Map<String, Object> wh = new LinkedHashMap<>();
        wh.put("delivered", 0L); wh.put("pending", 0L); wh.put("failed", 0L);
        db.sql("SELECT status, count(*) c FROM webhook_events GROUP BY status").query().listOfRows()
          .forEach(r -> wh.put(String.valueOf(r.get("status")).toLowerCase(), r.get("c")));
        out.put("webhooks", wh);
        out.put("fraud_blocks", db.sql("SELECT count(*) FROM fraud_decisions").query(Long.class).single());
        Map<String, Object> vol = new LinkedHashMap<>();
        db.sql("SELECT currency, sum(amount) v FROM payment_sessions WHERE status='APPROVED' GROUP BY currency").query().listOfRows()
          .forEach(r -> vol.put(String.valueOf(r.get("currency")).trim(), r.get("v")));
        out.put("volume_by_currency", vol);
        return out;
    }
}
