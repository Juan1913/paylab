package com.paylab.core.provider.mercadopago;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.paylab.core.merchant.Merchant;
import com.paylab.core.obs.Events;
import com.paylab.core.provider.MerchantProvisioner;
import com.paylab.core.provider.Notification;
import com.paylab.core.provider.NotificationEvent;
import com.paylab.core.provider.ProviderAdapter;
import com.paylab.core.provider.Redirect;
import com.paylab.core.session.SessionRow;
import com.paylab.core.util.Crypto;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Matcher;
import org.springframework.stereotype.Component;

/**
 * Perfil Mercado Pago (API fijada: "v1" en el cuerpo del webhook; Checkout Pro + Payments + Webhooks segun la ficha).
 * Comercios desde MERCADOPAGO_n_ACCESS_TOKEN / _PUBLIC_KEY / _WEBHOOK_SECRET / _WEBHOOK_URL / _RETURN_HOSTS / _NAME.
 */
@Component
public class MercadoPagoAdapter implements ProviderAdapter {
    static final String PROFILE = MpPayments.PROFILE;
    private final ObjectMapper om; private final MpPayments payments;
    public MercadoPagoAdapter(ObjectMapper om, MpPayments payments) { this.om = om; this.payments = payments; }

    @Override public String profile() { return PROFILE; }

    @Override
    public void provision(MerchantProvisioner p) {
        for (int n = 1; n <= 9; n++) {
            String pre = "MERCADOPAGO_" + n + "_", tok = System.getenv(pre + "ACCESS_TOKEN");
            if (tok == null || tok.isBlank()) continue;
            Matcher t = MpAuth.TOKEN.matcher(tok);
            if (!t.matches()) throw new IllegalStateException(pre + "ACCESS_TOKEN debe tener formato LAB-<collector_id>-<32 hex>");
            String pub = System.getenv(pre + "PUBLIC_KEY"), whsec = System.getenv(pre + "WEBHOOK_SECRET"), url = System.getenv(pre + "WEBHOOK_URL");
            if (pub == null || !MpAuth.PUBKEY.matcher(pub).matches() || !pub.contains("-" + t.group(1) + "-"))
                throw new IllegalStateException(pre + "PUBLIC_KEY invalida o de otro collector_id");
            if (whsec == null || whsec.length() < 16 || url == null) throw new IllegalStateException("faltan WEBHOOK_SECRET/WEBHOOK_URL de " + pre);
            p.upsert(new MerchantProvisioner.Spec("mer_mp_" + t.group(1), System.getenv().getOrDefault(pre + "NAME", "Comercio MP lab " + n),
                    PROFILE, null, Crypto.sha256Hex(tok), t.group(1), Map.of("webhook_secret", whsec, "public_key", pub), url,
                    System.getenv().getOrDefault(pre + "RETURN_HOSTS", "localhost,merchantsim")));
        }
    }

    /**
     * Intentos a +0, +15 min, +30 min, +6 h, +48 h, +96 h desde el primer envio (decision de laboratorio sobre el diagrama de la doc;
     * la doc solo fija "cada 15 minutos... despues del tercer intento el plazo sera prorrogado"). Esperas entre intentos en segundos.
     */
    @Override public long[] retryBackoffSeconds() { return new long[]{900, 900, 19_800, 151_200, 172_800}; }

    /** MP solo da por recibida la notificacion con 200 o 201 (timeout de 22 s: el RestClient compartido usa 5 s, mas estricto). */
    @Override public boolean delivered(int httpStatus) { return httpStatus == 200 || httpStatus == 201; }

    @Override
    public Notification buildNotification(Merchant m, Map<String, String> cfg, NotificationEvent ev, int attempt) {
        Optional<SessionRow> so = payments.loadSession(ev.sessionId());
        if (so.isEmpty()) return null;
        SessionRow s = so.get();
        boolean paid = ev.type().equals("payment.approved") || ev.type().equals("payment.declined");
        Optional<String> existing = payments.paymentIdFor(s.id());
        // En Checkout Pro el pago nace cuando el comprador paga; cancelar/expirar sin pago no genera notificacion de payment.
        if (!paid && existing.isEmpty()) return null;
        String pid = existing.orElseGet(() -> payments.ensurePayment(s, Map.of()));
        String action;
        Map<String, String> d = payments.paymentData(pid);
        String first = d.get("created_event");
        if (first == null && paid) { payments.updateData(pid, s, "created_event", ev.id()); first = ev.id(); }
        action = ev.id().equals(first) ? "payment.created" : "payment.updated";
        try {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("action", action);
            body.put("api_version", "v1");
            body.put("data", Map.of("id", pid));
            body.put("date_created", OffsetDateTime.ofInstant(java.time.Instant.ofEpochSecond(ev.created()), ZoneOffset.UTC).format(MpPayments.ISO));
            body.put("id", notificationId(ev.id()));
            body.put("live_mode", false);
            body.put("type", "payment");
            body.put("user_id", Long.parseLong(m.lookupKey()));
            String json = om.writeValueAsString(body);
            String requestId = UUID.randomUUID().toString();
            String sig = MpSignature.header(cfg.get("webhook_secret"), pid, requestId, System.currentTimeMillis());
            // La URL de destino es SIEMPRE la registrada del comercio; MP anade data.id y type a la query.
            String base = m.webhookUrl();
            // Como el MP real: los parametros de query del notification_url de la preferencia se conservan en la entrega
            // (el destino sigue siendo la URL registrada del comercio; solo se reutiliza la query).
            String extra = payments.preferenceFor(s.id()).map(r -> r.data().get("notification_url")).map(MercadoPagoAdapter::queryOf).orElse(null);
            String url = base + (base.contains("?") ? "&" : "?") + (extra == null ? "" : extra + "&") + "data.id=" + pid + "&type=payment";
            Events.log("mercadopago_notification_built", "event_id", ev.id(), "action", action, "attempt", attempt, "merchant_id", m.id());
            return new Notification(url, json, Map.of("Content-Type", "application/json", "x-signature", sig, "x-request-id", requestId));
        } catch (JsonProcessingException e) { throw new IllegalStateException(e); }
    }

    /** Id numerico estable por evento (el "id" de la notificacion en MP es numerico). */
    static String queryOf(String u) {
        if (u == null) return null;
        int i = u.indexOf('?'); if (i < 0) return null;
        String q = u.substring(i + 1); int h = q.indexOf('#'); if (h >= 0) q = q.substring(0, h);
        return q.matches("[A-Za-z0-9._~%=&-]{1,200}") ? q : null;
    }

    static long notificationId(String eventId) {
        try {
            byte[] h = MessageDigest.getInstance("SHA-256").digest(eventId.getBytes(StandardCharsets.UTF_8));
            long v = 0; for (int i = 0; i < 6; i++) v = (v << 8) | (h[i] & 0xff);
            return 10_000_000_000L + (v % 89_999_999_999L);
        } catch (Exception e) { throw new IllegalStateException(e); }
    }

    /** Vuelta al comercio segun back_urls de la preferencia. Parametros informativos: la verdad es GET /v1/payments/{id}. */
    @Override
    public Redirect redirectAfter(Merchant m, SessionRow s, Map<String, Object> view) {
        Optional<com.paylab.core.provider.ProviderRefs.Ref> pref = payments.preferenceFor(s.id());
        if (pref.isEmpty()) return Redirect.get(s.returnUrl(), new LinkedHashMap<>());
        Map<String, String> pd = pref.get().data();
        boolean attempted = payments.lastAttempt(s.id()).isPresent();
        String pid = attempted ? payments.ensurePayment(s, Map.of()) : payments.paymentIdFor(s.id()).orElse(null);
        MpStatus.Pay p = pid == null ? null : payments.statusOf(s, payments.paymentData(pid));
        String slot = p == null ? "failure" : switch (p.status()) {
            case "approved" -> "success"; case "pending", "in_process", "authorized" -> "pending"; default -> "failure"; };
        String url = pd.get(slot) != null ? pd.get(slot) : s.returnUrl();
        Map<String, String> q = new LinkedHashMap<>();
        q.put("collection_id", pid == null ? "null" : pid);
        q.put("collection_status", p == null ? "null" : p.status());
        q.put("payment_id", pid == null ? "null" : pid);
        q.put("status", p == null ? "null" : p.status());
        q.put("external_reference", pd.get("external_reference") == null ? "null" : pd.get("external_reference"));
        q.put("payment_type", pid == null ? "null" : "credit_card");
        q.put("merchant_order_id", pid == null ? "null" : String.valueOf(notificationId("mo:" + s.id())));
        q.put("preference_id", pref.get().ref());
        q.put("site_id", "MCO");
        q.put("processing_mode", "aggregator");
        q.put("merchant_account_id", "null");
        return Redirect.get(url, q);
    }

    /** Mercado Pago espera hasta 22 s la respuesta del comercio (ficha, seccion webhook). */
    @Override public int deliveryTimeoutSeconds() { return 22; }
}
