package com.paylab.core.provider.mercadopago;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.paylab.core.merchant.Merchant;
import com.paylab.core.provider.ProviderRefs;
import com.paylab.core.session.SessionRow;
import java.math.BigDecimal;
import java.security.SecureRandom;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * Objetos "payment" de Mercado Pago sobre sesiones canonicas. Sin dependencia de SessionService (evita ciclos con el adaptador).
 * Ids de pago: numericos de 11 digitos, aleatorios (no secuenciales), mapeados con ProviderRefs (kind "payment").
 * Un pago por sesion: la fila kind "sess_payment" (clave = id de sesion) garantiza una unica asignacion aunque haya carreras.
 */
@Component
public class MpPayments {
    static final String PROFILE = "mercadopago";
    static final DateTimeFormatter ISO = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSSxxx");
    private static final SecureRandom RNG = new SecureRandom();
    record Att(String result, String code, String threeDs, String brand, String last4, String bin, String authCode, OffsetDateTime at) {}

    private final JdbcClient db; private final ProviderRefs refs; private final ObjectMapper om;
    public MpPayments(JdbcClient db, ProviderRefs refs, ObjectMapper om) { this.db = db; this.refs = refs; this.om = om; }

    static String iso(OffsetDateTime t) { return t == null ? null : t.withOffsetSameInstant(ZoneOffset.UTC).format(ISO); }
    static String now() { return OffsetDateTime.now(ZoneOffset.UTC).format(ISO); }

    /** Id numerico de 11 digitos (1e10..1e11-1), seguro en JS. */
    static long randomId() { return 10_000_000_000L + (long) (RNG.nextDouble() * 89_999_999_999L); }

    public Optional<SessionRow> loadSession(String id) {
        return db.sql("SELECT * FROM payment_sessions WHERE id=?").param(id).query(SessionRow.class).optional();
    }
    public Optional<String> paymentIdFor(String sessionId) {
        return refs.findAny(PROFILE, "sess_payment", sessionId).map(r -> r.data().get("id"));
    }
    public Optional<ProviderRefs.Ref> preferenceFor(String sessionId) { return refs.forSession(PROFILE, "preference", sessionId); }
    public Map<String, String> paymentData(String paymentId) {
        return refs.findAny(PROFILE, "payment", paymentId).map(ProviderRefs.Ref::data).orElse(Map.of());
    }

    /** Devuelve el id de pago de la sesion, asignandolo si aun no existe. {@code extra} aporta datos del pago creado por API. */
    public String ensurePayment(SessionRow s, Map<String, String> extra) {
        Optional<String> ex = paymentIdFor(s.id());
        if (ex.isPresent()) return ex.get();
        String id;
        do { id = Long.toString(randomId()); } while (refs.findAny(PROFILE, "payment", id).isPresent());
        Map<String, String> d = new LinkedHashMap<>();
        preferenceFor(s.id()).ifPresent(p -> {
            d.put("source", "preference");
            for (String k : new String[]{"description", "payer_email", "external_reference", "notification_url"})
                if (p.data().get(k) != null) d.put(k, p.data().get(k));
        });
        d.putIfAbsent("source", "api");
        d.putAll(extra);
        d.put("created_at", now());
        int n;
        try {
            n = db.sql("INSERT INTO provider_refs(profile,kind,ref,session_id,merchant_id,data) VALUES(?,?,?,?,?,?) ON CONFLICT DO NOTHING")
                    .params(PROFILE, "sess_payment", s.id(), s.id(), s.merchantId(), om.writeValueAsString(Map.of("id", id))).update();
        } catch (JsonProcessingException e) { throw new IllegalStateException(e); }
        if (n == 0) return paymentIdFor(s.id()).orElseThrow();
        refs.put(PROFILE, "payment", id, s.id(), s.merchantId(), d);
        return id;
    }

    public void updateData(String paymentId, SessionRow s, String key, String value) {
        Map<String, String> d = new LinkedHashMap<>(paymentData(paymentId));
        d.put(key, value);
        refs.put(PROFILE, "payment", paymentId, s.id(), s.merchantId(), d);
    }

    Optional<Att> lastAttempt(String sessionId) {
        return db.sql("SELECT result,response_code,three_ds,brand,last4,bin,auth_code,created_at FROM payment_attempts WHERE session_id=? AND token IS NOT NULL ORDER BY created_at DESC LIMIT 1")
                .param(sessionId).query((rs, i) -> new Att(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4), rs.getString(5),
                        rs.getString(6), rs.getString(7), rs.getObject(8, OffsetDateTime.class))).optional();
    }

    MpStatus.Pay statusOf(SessionRow s, Map<String, String> data) {
        Optional<Att> a = lastAttempt(s.id());
        return MpStatus.map(s.status(), a.map(Att::result).orElse(null), a.map(Att::code).orElse(null), "collector".equals(data.get("cancel_by")));
    }

    /** Representacion JSON del pago (campos de GET /v1/payments/{id}). */
    public Map<String, Object> view(SessionRow s, String paymentId, Merchant m) {
        Map<String, String> d = paymentData(paymentId);
        Optional<Att> a = lastAttempt(s.id());
        MpStatus.Pay p = statusOf(s, d);
        OffsetDateTime updated = db.sql("SELECT updated_at FROM payment_sessions WHERE id=?").param(s.id())
                .query((rs, i) -> rs.getObject(1, OffsetDateTime.class)).optional().orElse(s.createdAt());
        boolean approved = p.status().equals("approved");
        Map<String, Object> v = new LinkedHashMap<>();
        v.put("id", Long.parseLong(paymentId));
        v.put("date_created", d.getOrDefault("created_at", iso(s.createdAt())));
        v.put("date_approved", approved ? iso(a.map(Att::at).orElse(updated)) : null);
        v.put("date_last_updated", iso(updated));
        v.put("date_of_expiration", p.status().equals("pending") || p.status().equals("in_process") ? iso(s.expiresAt()) : null);
        v.put("money_release_date", approved ? iso(a.map(Att::at).orElse(updated).plusDays(14)) : null);
        v.put("operation_type", "regular_payment");
        v.put("payment_method_id", a.map(x -> MpStatus.methodId(x.brand())).orElse(null));
        v.put("payment_type_id", a.isPresent() ? "credit_card" : null);
        v.put("status", p.status());
        v.put("status_detail", p.detail());
        v.put("currency_id", s.currency());
        v.put("description", d.get("description"));
        v.put("live_mode", false);
        v.put("processing_mode", "aggregator");
        v.put("collector_id", Long.parseLong(m.lookupKey()));
        Map<String, Object> payer = new LinkedHashMap<>();
        payer.put("email", d.get("payer_email")); payer.put("type", "customer");
        v.put("payer", payer);
        v.put("metadata", Map.of());
        v.put("external_reference", d.get("external_reference"));
        v.put("transaction_amount", BigDecimal.valueOf(s.amount(), 2));
        v.put("transaction_amount_refunded", 0);
        v.put("captured", approved);
        v.put("binary_mode", false);
        v.put("installments", Integer.parseInt(d.getOrDefault("installments", "1")));
        if (a.isPresent()) {
            Map<String, Object> card = new LinkedHashMap<>();
            card.put("first_six_digits", a.get().bin()); card.put("last_four_digits", a.get().last4());
            v.put("card", card);
            if (approved) v.put("authorization_code", a.get().authCode());
        }
        v.put("notification_url", d.get("notification_url"));
        return v;
    }
}
