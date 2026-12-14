package com.paylab.core.provider.paypal;

import com.fasterxml.jackson.core.JsonGenerator;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.paylab.core.config.Props;
import com.paylab.core.merchant.Merchant;
import com.paylab.core.provider.MerchantProvisioner;
import com.paylab.core.provider.Notification;
import com.paylab.core.provider.NotificationEvent;
import com.paylab.core.provider.ProviderAdapter;
import com.paylab.core.provider.ProviderRefs;
import com.paylab.core.provider.Redirect;
import com.paylab.core.session.SessionRow;
import com.paylab.core.util.Crypto;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.springframework.stereotype.Component;

/**
 * Perfil PayPal (Orders v2 + Payments v2 + Webhooks), puerto del contrato publico. Version emulada: Orders v2 / esquema 2.36
 * (ver docs/providers/paypal.md). Firma de webhooks: RSA-SHA256 sobre id|time|webhookId|crc32 con certificado autofirmado de laboratorio.
 */
@Component
public class PaypalAdapter implements ProviderAdapter {
    private final ObjectMapper om; private final ProviderRefs refs; private final PaypalSigner signer; private final PaypalResources res; private final Props props;
    public PaypalAdapter(ObjectMapper om, ProviderRefs refs, PaypalSigner signer, PaypalResources res, Props props) {
        this.om = om.copy().enable(JsonGenerator.Feature.ESCAPE_NON_ASCII);   // cuerpo 100% ASCII: el CRC32 no depende del charset
        this.refs = refs; this.signer = signer; this.res = res; this.props = props;
    }
    @Override public String profile() { return PaypalAuth.PROFILE; }

    static String certBase(Props props) {
        String b = System.getenv("PAYPAL_CERT_BASE_URL");
        String u = (b == null || b.isBlank()) ? props.publicBaseUrl() : b.trim();
        return u.endsWith("/") ? u.substring(0, u.length() - 1) : u;
    }

    @Override
    public void provision(MerchantProvisioner p) {
        for (int n = 1; n <= 9; n++) {
            String pre = "PAYPAL_MERCHANT_" + n + "_";
            String cid = System.getenv(pre + "CLIENT_ID");
            if (cid == null || cid.isBlank()) continue;
            String secret = System.getenv(pre + "CLIENT_SECRET"), wid = System.getenv(pre + "WEBHOOK_ID"), url = System.getenv(pre + "WEBHOOK_URL");
            if (!cid.matches("lab_pp_client_[A-Za-z0-9]{16,64}")) throw new IllegalStateException(pre + "CLIENT_ID con formato invalido (lab_pp_client_...)");
            if (secret == null || !secret.matches("lab_pp_secret_[A-Za-z0-9]{24,96}")) throw new IllegalStateException(pre + "CLIENT_SECRET con formato invalido (lab_pp_secret_...)");
            if (wid == null || !wid.matches("[A-Za-z0-9]{10,50}")) throw new IllegalStateException(pre + "WEBHOOK_ID invalido (alfanumerico)");
            if (url == null || url.isBlank()) throw new IllegalStateException("falta " + pre + "WEBHOOK_URL");
            // La URL de notificacion es SIEMPRE la registrada aqui; la API no acepta ninguna por peticion.
            p.upsert(new MerchantProvisioner.Spec("mer_pp" + Crypto.sha256Hex(cid).substring(0, 10), System.getenv().getOrDefault(pre + "NAME", "PayPal demo " + n),
                    PaypalAuth.PROFILE, null, Crypto.sha256Hex(secret), cid, Map.of("webhook_id", wid), url,
                    System.getenv().getOrDefault(pre + "RETURN_HOSTS", "localhost,merchantsim")));
        }
    }

    @Override public long[] retryBackoffSeconds() { return PaypalPolicy.WEBHOOK_BACKOFF; }
    /** PayPal: solo 2xx cuenta como entregado; cualquier otro codigo reintenta. */
    @Override public boolean delivered(int httpStatus) { return httpStatus >= 200 && httpStatus < 300; }

    @Override
    public Notification buildNotification(Merchant m, Map<String, String> cfg, NotificationEvent ev, int attempt) {
        String type; String rtype, summary; Object resource;
        if (ev.type().startsWith("paypal.")) {
            type = ev.type().substring(7);
            rtype = String.valueOf(ev.session().get("resource_type")); summary = String.valueOf(ev.session().get("summary")); resource = ev.session().get("resource");
        } else if (ev.type().equals("payment.approved")) {
            Optional<ProviderRefs.Ref> o = refs.forSession(PaypalAuth.PROFILE, PaypalResources.KIND_ORDER, ev.sessionId());
            if (o.isEmpty()) return null;
            type = "CHECKOUT.ORDER.APPROVED"; rtype = "checkout-order"; summary = "An order has been approved by buyer";
            resource = res.order(o.get(), "APPROVED", Instant.ofEpochSecond(ev.created()), null, List.of(), null);
        } else return null;   // declined/expired/cancelled: PayPal no emite evento de webhook para el abandono de la aprobacion
        String webhookId = cfg.get("webhook_id");
        if (webhookId == null) return null;
        try {
            String eid = PaypalIds.webhookEventId(ev.id());
            Map<String, Object> e = new LinkedHashMap<>();
            e.put("id", eid); e.put("create_time", PaypalResources.iso(ev.created())); e.put("resource_type", rtype); e.put("event_version", "1.0");
            e.put("event_type", type); e.put("summary", summary); e.put("resource_version", "2.0"); e.put("resource", resource);
            e.put("links", List.of(PaypalResources.link(res.api() + "/v1/notifications/webhooks-events/" + eid, "self", "GET"),
                    PaypalResources.link(res.api() + "/v1/notifications/webhooks-events/" + eid + "/resend", "resend", "POST")));
            String body = om.writeValueAsString(e);
            byte[] raw = body.getBytes(StandardCharsets.UTF_8);
            // Cada intento se firma de nuevo: transmission id y hora frescos; el cuerpo (y su CRC32) es identico entre reintentos.
            String tid = UUID.randomUUID().toString(), time = PaypalResources.iso(Instant.now());
            Map<String, String> h = new LinkedHashMap<>();
            h.put("Content-Type", "application/json");
            h.put("PAYPAL-TRANSMISSION-ID", tid); h.put("PAYPAL-TRANSMISSION-TIME", time);
            h.put("PAYPAL-TRANSMISSION-SIG", signer.sign(tid, time, webhookId, raw));
            h.put("PAYPAL-CERT-URL", certBase(props) + "/paypal/certs/" + signer.certId() + ".pem");
            h.put("PAYPAL-AUTH-ALGO", PaypalSigner.AUTH_ALGO);
            return new Notification(m.webhookUrl(), body, h);
        } catch (com.fasterxml.jackson.core.JsonProcessingException ex) { throw new IllegalStateException(ex); }
    }

    /**
     * Retorno del comprador. Aprobada: return_url?token=<ORDER_ID>&PayerID=<PAYER_ID>; si no (cancelada, rechazada, expirada):
     * cancel_url (o return_url si no hay) con solo token. Los parametros token/PayerID estan confirmados solo en la documentacion del flujo
     * Express Checkout archivado; para Orders v2 es decision de laboratorio. El estado en esta redireccion es informativo: la verdad es GET order/webhook.
     */
    @Override
    public Redirect redirectAfter(Merchant m, SessionRow s, Map<String, Object> sessionView) {
        Optional<ProviderRefs.Ref> o = refs.forSession(PaypalAuth.PROFILE, PaypalResources.KIND_ORDER, s.id());
        if (o.isEmpty()) return ProviderAdapter.super.redirectAfter(m, s, sessionView);
        Map<String, String> q = new LinkedHashMap<>();
        q.put("token", o.get().ref());
        if (s.status().equals("APPROVED")) { q.put("PayerID", PaypalIds.payerId(s.id())); return Redirect.get(s.returnUrl(), q); }
        return Redirect.get(s.cancelUrl() != null ? s.cancelUrl() : s.returnUrl(), q);
    }
}
