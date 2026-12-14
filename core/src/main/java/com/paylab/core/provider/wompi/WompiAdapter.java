package com.paylab.core.provider.wompi;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.paylab.core.merchant.Merchant;
import com.paylab.core.obs.Events;
import com.paylab.core.provider.*;
import com.paylab.core.session.SessionRow;
import com.paylab.core.util.Crypto;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import org.springframework.stereotype.Component;

/**
 * Perfil wompi (Wompi Colombia, API v1). Eventos: POST transaction.updated a la URL de eventos REGISTRADA del comercio (nunca la de una
 * peticion), con signature.checksum = SHA-256(valores de properties + timestamp + secreto de eventos) y cabecera X-Event-Checksum.
 * No depende de SessionService para evitar el ciclo SessionService -> WebhookService -> ProviderRegistry -> adaptador.
 */
@Component
public class WompiAdapter implements ProviderAdapter {
    static final List<String> PROPERTIES = List.of("transaction.id", "transaction.status", "transaction.amount_in_cents");
    private static final DateTimeFormatter ISO_MS = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'").withZone(ZoneOffset.UTC);
    private final ObjectMapper om; private final ProviderRefs refs; private final WompiViews views;
    public WompiAdapter(ObjectMapper om, ProviderRefs refs, WompiViews views) { this.om = om; this.refs = refs; this.views = views; }
    @Override public String profile() { return "wompi"; }

    private static String env(int n, String k) {
        String v = System.getenv("WOMPI_" + n + "_" + k);
        return v == null || v.isBlank() ? null : v;
    }

    @Override
    public void provision(MerchantProvisioner p) {
        for (int n = 1; n <= 9; n++) {
            String pub = env(n, "PUBLIC_KEY");
            if (pub == null) continue;
            String prv = env(n, "PRIVATE_KEY"), ev = env(n, "EVENTS_SECRET"), integ = env(n, "INTEGRITY_SECRET");
            String url = env(n, "WEBHOOK_URL") != null ? env(n, "WEBHOOK_URL") : System.getenv("WOMPI_WEBHOOK_URL");
            Matcher a = WompiAuth.PUB.matcher(pub), b = prv == null ? null : WompiAuth.PRV.matcher(prv);
            if (!a.matches() || b == null || !b.matches() || !a.group(1).equals(b.group(1)))
                throw new IllegalStateException("WOMPI_" + n + ": llaves con formato invalido (pub_lab_<32hex>, prv_lab_<32hex>, mismo id)");
            if (ev == null || !ev.startsWith("lab_events_") || ev.length() < 27) throw new IllegalStateException("WOMPI_" + n + "_EVENTS_SECRET invalido (lab_events_...)");
            if (integ == null || !integ.startsWith("lab_integrity_") || integ.length() < 30) throw new IllegalStateException("WOMPI_" + n + "_INTEGRITY_SECRET invalido (lab_integrity_...)");
            if (url == null) throw new IllegalStateException("falta WOMPI_" + n + "_WEBHOOK_URL / WOMPI_WEBHOOK_URL (url de eventos)");
            p.upsert(new MerchantProvisioner.Spec("mer_wompi_" + n, System.getenv().getOrDefault("WOMPI_" + n + "_NAME", "Comercio Wompi lab " + n),
                    "wompi", null, null, a.group(1),
                    Map.of("public_key", pub, "private_key_hash", Crypto.sha256Hex(prv), "integrity_secret", integ, "webhook_secret", ev),
                    url, System.getenv().getOrDefault("WOMPI_" + n + "_RETURN_HOSTS", "localhost,merchantsim")));
        }
    }

    @Override
    public Notification buildNotification(Merchant m, Map<String, String> cfg, NotificationEvent ev, int attempt) {
        var ref = refs.forSession("wompi", WompiTransactions.KIND, ev.sessionId());
        if (ref.isEmpty()) return null; // sesion sin transaccion wompi: nada que notificar
        long ts = ev.created(); // fijo entre reintentos: es "el timestamp del evento"; sent_at = primera notificacion
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("transaction", views.transaction(ref.get(), ev.status(), ev.amount(), ev.currency(), null, null, m.name(), false));
        String checksum = WompiCrypto.eventChecksum(data, PROPERTIES, ts, cfg.get("webhook_secret"));
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("event", "transaction.updated");
        body.put("data", data);
        body.put("signature", Map.of("properties", PROPERTIES, "checksum", checksum));
        body.put("timestamp", ts); // raiz del evento, hermano de signature (confirmado en la doc oficial de eventos BRE-B; ver ficha)
        body.put("sent_at", ISO_MS.format(Instant.ofEpochSecond(ts)));
        try {
            Events.log("wompi_event_built", "merchant_id", m.id(), "event_id", ev.id(), "attempt", attempt);
            // URL: SIEMPRE la registrada del comercio.
            return new Notification(m.webhookUrl(), om.writeValueAsString(body),
                    Map.of("Content-Type", "application/json", "X-Event-Checksum", checksum));
        } catch (JsonProcessingException e) { throw new IllegalStateException(e); }
    }

    /** Doc oficial: 3 reintentos en 24 h (a ~30 min, 3 h y 24 h del primer intento). Esperas entre intentos: 30 min, 2,5 h, 21 h. */
    @Override public long[] retryBackoffSeconds() { return new long[]{1800, 9000, 75600}; }
    /** Doc oficial: cualquier respuesta distinta de HTTP 200 es fallo. */
    @Override public boolean delivered(int httpStatus) { return httpStatus == 200; }

    /** Vuelve al comercio en redirect-url con ?id=<transaccion>. Informativo: la verdad es la consulta por API / el evento. */
    @Override
    public Redirect redirectAfter(Merchant m, SessionRow s, Map<String, Object> sessionView) {
        return refs.forSession("wompi", WompiTransactions.KIND, s.id())
                .map(r -> Redirect.get(s.returnUrl(), new LinkedHashMap<>(Map.of("id", r.ref()))))
                .orElseGet(() -> ProviderAdapter.super.redirectAfter(m, s, sessionView));
    }
}
