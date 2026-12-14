package com.paylab.core.session;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.paylab.core.config.Props;
import com.paylab.core.merchant.Merchant;
import com.paylab.core.obs.Events;
import com.paylab.core.security.ApiException;
import com.paylab.core.util.Crypto;
import com.paylab.core.webhook.WebhookService;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.OffsetDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class SessionService {
    public record CreateReq(String reference, Long amount, String currency, String return_url, String cancel_url) {}
    public record Result(int status, Map<String, Object> body) {}
    private static final Set<String> CURRENCIES = Set.of("COP", "USD", "CLP", "MXN", "BRL", "ARS", "PEN");

    private final JdbcClient db; private final Props props; private final ObjectMapper om; private final WebhookService webhooks;
    public SessionService(JdbcClient db, Props props, ObjectMapper om, WebhookService webhooks) {
        this.db = db; this.props = props; this.om = om; this.webhooks = webhooks;
    }

    public String checkoutToken(String sessionId) {
        return Crypto.hmacHex(props.checkoutSecret().getBytes(StandardCharsets.UTF_8), "checkout:" + sessionId).substring(0, 40);
    }

    @Transactional
    public Result create(Merchant m, String idemKey, CreateReq r) {
        if (idemKey == null || idemKey.isBlank() || idemKey.length() > 64 || !idemKey.matches("[A-Za-z0-9._:-]+"))
            throw new ApiException(422, "idempotency_key_required", "Idempotency-Key obligatorio (max 64, [A-Za-z0-9._:-])");
        validate(m, r);
        String hash = Crypto.sha256Hex(String.join("|", r.reference(), String.valueOf(r.amount()), r.currency(),
                r.return_url(), String.valueOf(r.cancel_url())));
        int inserted = db.sql("INSERT INTO idempotency_keys(merchant_id,idem_key,request_hash) VALUES(?,?,?) ON CONFLICT DO NOTHING")
                .params(m.id(), idemKey, hash).update();
        if (inserted == 0) {
            var prev = db.sql("SELECT request_hash, response_body FROM idempotency_keys WHERE merchant_id=? AND idem_key=?")
                    .params(m.id(), idemKey).query((rs, i) -> new String[]{rs.getString(1), rs.getString(2)}).single();
            if (!prev[0].equals(hash)) throw new ApiException(409, "idempotency_conflict", "la clave ya se uso con otro cuerpo");
            try { return new Result(200, om.readValue(prev[1], new com.fasterxml.jackson.core.type.TypeReference<>() {})); }
            catch (Exception e) { throw new ApiException(409, "idempotency_in_progress", "peticion en curso"); }
        }
        String id = Crypto.id("ses_");
        db.sql("""
            INSERT INTO payment_sessions(id,merchant_id,reference,amount,currency,status,return_url,cancel_url,expires_at)
            VALUES(?,?,?,?,?,'CREATED',?,?, now() + (? * interval '1 minute'))""")
          .params(id, m.id(), r.reference(), r.amount(), r.currency(), r.return_url(), r.cancel_url(), props.sessionTtlMinutes()).update();
        Map<String, Object> body = view(find(id, m.id()).orElseThrow());
        try { db.sql("UPDATE idempotency_keys SET response_body=? WHERE merchant_id=? AND idem_key=?")
                .params(om.writeValueAsString(body), m.id(), idemKey).update(); }
        catch (JsonProcessingException e) { throw new IllegalStateException(e); }
        Events.log("session_created", "session_id", id, "merchant_id", m.id(), "amount", r.amount(), "currency", r.currency());
        return new Result(201, body);
    }

    private void validate(Merchant m, CreateReq r) {
        if (r == null || r.reference() == null || r.reference().isBlank() || r.reference().length() > 64)
            throw new ApiException(422, "invalid_reference", "reference 1..64 caracteres");
        if (r.amount() == null || r.amount() < 1 || r.amount() > 99_999_999L)
            throw new ApiException(422, "invalid_amount", "amount entero entre 1 y 99999999 (unidades menores)");
        if (r.currency() == null || !CURRENCIES.contains(r.currency()))
            throw new ApiException(422, "invalid_currency", "moneda no soportada");
        checkUrl(m, r.return_url(), true); if (r.cancel_url() != null) checkUrl(m, r.cancel_url(), false);
    }
    /** Defensa contra open redirect: solo hosts registrados del comercio. */
    private void checkUrl(Merchant m, String u, boolean required) {
        if (u == null || u.isBlank()) { if (required) throw new ApiException(422, "invalid_return_url", "return_url obligatorio"); return; }
        try {
            URI uri = URI.create(u);
            boolean okScheme = "https".equals(uri.getScheme()) || "http".equals(uri.getScheme());
            boolean okHost = uri.getHost() != null && uri.getUserInfo() == null
                    && List.of(m.returnHosts().split(",")).contains(uri.getHost());
            if (!okScheme || !okHost || u.length() > 2048) throw new IllegalArgumentException();
        } catch (IllegalArgumentException e) { throw new ApiException(422, "invalid_return_url", "URL no permitida para este comercio"); }
    }

    public Optional<SessionRow> find(String id, String merchantId) {
        expireIfDue(id);
        return db.sql("SELECT * FROM payment_sessions WHERE id=? AND merchant_id=?").params(id, merchantId).query(SessionRow.class).optional();
    }
    public Optional<SessionRow> findAny(String id) {
        expireIfDue(id);
        return db.sql("SELECT * FROM payment_sessions WHERE id=?").param(id).query(SessionRow.class).optional();
    }

    public Map<String, Object> view(SessionRow s) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", s.id()); m.put("status", s.status()); m.put("reference", s.reference());
        m.put("amount", s.amount()); m.put("currency", s.currency());
        if (s.open()) m.put("checkout_url", props.publicBaseUrl() + "/checkout/" + s.id() + "?t=" + checkoutToken(s.id()));
        m.put("expires_at", s.expiresAt()); m.put("created_at", s.createdAt());
        var last = db.sql("SELECT brand,last4,auth_code,three_ds FROM payment_attempts WHERE session_id=? AND token IS NOT NULL ORDER BY created_at DESC LIMIT 1")
                .param(s.id()).query((rs, i) -> {
                    Map<String, Object> p = new LinkedHashMap<>();
                    p.put("brand", rs.getString(1)); p.put("last4", rs.getString(2));
                    p.put("auth_code", rs.getString(3)); p.put("three_ds", rs.getString(4)); return p; }).optional();
        last.ifPresent(p -> m.put("payment", p));
        return m;
    }

    @Transactional
    public Optional<Map<String, Object>> cancel(String id, Merchant m) {
        var s = find(id, m.id());
        if (s.isEmpty()) return Optional.empty();
        if (!s.get().open()) throw new ApiException(409, "not_cancellable", "la sesion ya esta en estado " + s.get().status());
        finalizeSession(s.get(), "CANCELLED", "payment.cancelled");
        Events.log("session_cancelled", "session_id", id, "merchant_id", m.id());
        return Optional.of(view(find(id, m.id()).orElseThrow()));
    }

    /** Cierra la sesion y encola el webhook, una sola vez (UPDATE condicionado al estado abierto). */
    public boolean finalizeSession(SessionRow s, String status, String eventType) {
        int n = db.sql("UPDATE payment_sessions SET status=?, updated_at=now() WHERE id=? AND status IN ('CREATED','PENDING_AUTH','THREEDS_REQUIRED')")
                .params(status, s.id()).update();
        if (n == 1 && eventType != null) {
            SessionRow now = db.sql("SELECT * FROM payment_sessions WHERE id=?").param(s.id()).query(SessionRow.class).single();
            webhooks.enqueue(s.merchantId(), eventType, s.id(), view(now));
        }
        return n == 1;
    }

    private void expireIfDue(String id) {
        db.sql("SELECT * FROM payment_sessions WHERE id=? AND status IN ('CREATED','PENDING_AUTH','THREEDS_REQUIRED') AND expires_at < now()")
          .param(id).query(SessionRow.class).optional().ifPresent(s -> {
              if (finalizeSession(s, "EXPIRED", "payment.expired")) Events.log("session_expired", "session_id", s.id());
          });
    }
    @Scheduled(fixedDelay = 30_000)
    public void expireSweep() {
        db.sql("SELECT * FROM payment_sessions WHERE status IN ('CREATED','PENDING_AUTH','THREEDS_REQUIRED') AND expires_at < now() LIMIT 100")
          .query(SessionRow.class).list().forEach(s -> {
              if (finalizeSession(s, "EXPIRED", "payment.expired")) Events.log("session_expired", "session_id", s.id()); });
    }
}
