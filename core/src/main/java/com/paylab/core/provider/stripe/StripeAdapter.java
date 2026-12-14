package com.paylab.core.provider.stripe;

import com.paylab.core.merchant.Merchant;
import com.paylab.core.obs.Events;
import com.paylab.core.provider.MerchantProvisioner;
import com.paylab.core.provider.Notification;
import com.paylab.core.provider.NotificationEvent;
import com.paylab.core.provider.ProviderAdapter;
import com.paylab.core.provider.ProviderRefs;
import com.paylab.core.provider.Redirect;
import com.paylab.core.session.SessionRow;
import com.paylab.core.util.Crypto;
import java.net.URI;
import java.time.Instant;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * Perfil Stripe (API {@code 2026-11-18.endive}). Notificaciones: objeto Event firmado con
 * {@code Stripe-Signature: t=<ts>,v1=HMAC_SHA256(whsec_ completo como bytes, t.cuerpo)}. Reintentos y criterio de entrega: ver
 * {@link #retryBackoffSeconds()} y {@link #delivered(int)}.
 *
 * <p>El SPI entrega UN evento canonico por finalizacion de sesion, pero Stripe emite varios (p. ej. checkout.session.completed y
 * payment_intent.succeeded). El adaptador envia el primero con el id del evento canonico y encola los restantes en
 * {@code webhook_events} con ids deterministas (INSERT ... ON CONFLICT DO NOTHING: idempotente aunque se reconstruya en cada reintento).
 * Esos eventos derivados viajan con tipo {@code stripe:<tipo>}.
 */
@Component
public class StripeAdapter implements ProviderAdapter {
    static final String DERIVED = "stripe:";
    private final JdbcClient db; private final ProviderRefs refs; private final StripeViews views;
    public StripeAdapter(JdbcClient db, ProviderRefs refs, StripeViews views) { this.db = db; this.refs = refs; this.views = views; }
    @Override public String profile() { return "stripe"; }

    @Override
    public void provision(MerchantProvisioner p) {
        for (int n = 1; n <= 9; n++) {
            String pre = "STRIPE_MERCHANT_" + n + "_", sk = System.getenv(pre + "SK");
            if (sk == null || sk.isBlank()) continue;
            var k = StripeKeys.parse(sk).filter(x -> x.type().equals("sk")).orElseThrow(() -> new IllegalStateException(pre + "SK con formato invalido (sk_test_lab_<8hex><32hex>)"));
            Map<String, String> cfg = new LinkedHashMap<>();
            cfg.put("sk_hash", Crypto.sha256Hex(k.secret()));
            for (String t : new String[]{"RK", "PK"}) {
                String v = System.getenv(pre + t);
                if (v == null || v.isBlank()) continue;
                var kk = StripeKeys.parse(v).filter(x -> x.type().equals(t.toLowerCase()) && x.id().equals(k.id()))
                        .orElseThrow(() -> new IllegalStateException(pre + t + " invalida (mismo id de 8 hex que la SK)"));
                cfg.put(t.toLowerCase() + "_hash", Crypto.sha256Hex(kk.secret()));
            }
            String whsec = System.getenv(pre + "WHSEC"), url = System.getenv(pre + "WEBHOOK_URL");
            if (whsec == null || !whsec.startsWith("whsec_") || whsec.length() < 16) throw new IllegalStateException(pre + "WHSEC debe empezar por whsec_");
            if (url == null || !(url.startsWith("http://") || url.startsWith("https://"))) throw new IllegalStateException(pre + "WEBHOOK_URL invalida");
            cfg.put("webhook_secret", whsec);
            p.upsert(new MerchantProvisioner.Spec("mer_" + k.id(), System.getenv().getOrDefault(pre + "NAME", "Comercio Stripe " + n),
                    "stripe", null, null, k.id(), cfg, url, System.getenv().getOrDefault(pre + "RETURN_HOSTS", "localhost,merchantsim")));
        }
    }

    @Override
    public Notification buildNotification(Merchant m, Map<String, String> cfg, NotificationEvent ev, int attempt) {
        SessionRow row = db.sql("SELECT * FROM payment_sessions WHERE id=?").param(ev.sessionId()).query(SessionRow.class).optional().orElse(null);
        var cs = refs.forSession("stripe", "cs", ev.sessionId()).orElse(null);
        var pi = refs.forSession("stripe", "pi", ev.sessionId()).orElse(null);
        if (row == null || cs == null || pi == null || !row.merchantId().equals(m.id())) return null;

        String type, eventId = ev.id();
        if (ev.type().startsWith(DERIVED)) type = ev.type().substring(DERIVED.length());
        else {
            List<String> types = StripeViews.eventTypes(ev.type(), views.hasAttempts(row.id()));
            if (types.isEmpty()) return null;
            type = types.get(0);
            for (int i = 1; i < types.size(); i++) enqueueDerived(m, ev, types.get(i));
        }
        String canon = ev.status();
        Map<String, Object> obj = type.startsWith("checkout.session.")
                ? views.session(canon, row, cs, pi, null, false)
                : views.paymentIntent(canon, row, cs, pi, null, false);
        String body = StripeJson.write(StripeViews.event(eventId, type, ev.created(), obj, 1));
        String whsec = cfg.get("webhook_secret");
        if (whsec == null || whsec.isEmpty()) throw new IllegalStateException("comercio sin whsec");
        String sig = StripeSignature.header(whsec, Instant.now().getEpochSecond(), body);   // marca de tiempo fresca en cada intento
        return new Notification(m.webhookUrl(), body, Map.of("Content-Type", "application/json; charset=utf-8",
                "User-Agent", "PayLab-Stripe/1.0", "Stripe-Signature", sig));
    }

    private void enqueueDerived(Merchant m, NotificationEvent ev, String stripeType) {
        String id = "evt_" + Crypto.sha256Hex(ev.id() + "|" + stripeType).substring(0, 26);
        String payload = StripeJson.write(Map.of("type", DERIVED + stripeType, "created", ev.created(), "session", ev.session()));
        int n = db.sql("INSERT INTO webhook_events(id,merchant_id,session_id,type,payload,profile) VALUES(?,?,?,?,?,'stripe') ON CONFLICT (id) DO NOTHING")
                .params(id, m.id(), ev.sessionId(), DERIVED + stripeType, payload).update();
        if (n == 1) Events.log("stripe_event_derived", "event_id", id, "type", stripeType, "from", ev.id(), "session_id", ev.sessionId(), "merchant_id", m.id());
    }

    /**
     * Reintentos. Stripe: sandbox = 3 reintentos "en unas horas"; live = backoff exponencial hasta 3 dias (calendario exacto NO publicado).
     * El lab solo emite modo test, por lo que aplica la politica sandbox: DECISION DE LABORATORIO 5 min, 30 min y 2 h
     * (sobreescribible con STRIPE_RETRY_BACKOFF_SECONDS="5,10,20" solo para pruebas aceleradas).
     */
    @Override
    public long[] retryBackoffSeconds() {
        String v = System.getenv("STRIPE_RETRY_BACKOFF_SECONDS");
        if (v == null || v.isBlank()) return new long[]{300, 1800, 7200};
        try {
            long[] r = Arrays.stream(v.split(",")).map(String::trim).mapToLong(Long::parseLong).toArray();
            if (r.length == 0 || r.length > 20 || Arrays.stream(r).anyMatch(x -> x < 1 || x > 3 * 86400)) throw new NumberFormatException();
            return r;
        } catch (NumberFormatException e) { return new long[]{300, 1800, 7200}; }
    }

    /** Solo 2xx cuenta como entregado (3xx/4xx/5xx/timeout = fallo). No se acepta 409 como en el perfil generico. */
    @Override public boolean delivered(int httpStatus) { return httpStatus >= 200 && httpStatus < 300; }

    /** success_url (con {CHECKOUT_SESSION_ID} ya sustituido al crear) si se pago; si no, cancel_url o, en su defecto, success_url. Informativo. */
    @Override
    public Redirect redirectAfter(Merchant m, SessionRow s, Map<String, Object> sessionView) {
        boolean paid = s.status().equals("APPROVED");
        String url = (!paid && s.cancelUrl() != null) ? s.cancelUrl() : s.returnUrl();
        return Redirect.get(url, Map.of());
    }
}
