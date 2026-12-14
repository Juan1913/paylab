package com.paylab.core.provider.placetopay;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.paylab.core.merchant.Merchant;
import com.paylab.core.provider.MerchantProvisioner;
import com.paylab.core.provider.Notification;
import com.paylab.core.provider.NotificationEvent;
import com.paylab.core.provider.ProviderAdapter;
import com.paylab.core.provider.ProviderRefs;
import com.paylab.core.provider.Redirect;
import com.paylab.core.session.SessionRow;
import com.paylab.core.util.Crypto;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import org.springframework.stereotype.Component;

/**
 * Perfil PlacetoPay WebCheckout (API de sesiones /api/session). Variables de entorno (por comercio n = 1..9):
 * PLACETOPAY_n_LOGIN, PLACETOPAY_n_SECRET (secretKey, solo servidor), PLACETOPAY_n_WEBHOOK_URL (o PLACETOPAY_WEBHOOK_URL + "/n"),
 * PLACETOPAY_n_RETURN_HOSTS, PLACETOPAY_n_ACTIVE=false (opcional: el sitio responde 104).
 *
 * <p>Notificaciones: POST {status, requestId, reference, signature} a la URL REGISTRADA del comercio, UNA sola vez (sin reintentos).
 */
@Component
public class PlacetoPayAdapter implements ProviderAdapter {
    private final ObjectMapper om; private final ProviderRefs refs;
    public PlacetoPayAdapter(ObjectMapper om, ProviderRefs refs) {
        this.om = om.copy().setSerializationInclusion(JsonInclude.Include.ALWAYS); this.refs = refs;
    }
    @Override public String profile() { return PtpAuth.PROFILE; }

    @Override
    public void provision(MerchantProvisioner p) {
        String base = System.getenv("PLACETOPAY_WEBHOOK_URL");
        for (int n = 1; n <= 9; n++) {
            String login = System.getenv("PLACETOPAY_" + n + "_LOGIN");
            if (login == null || login.isBlank()) continue;
            String secret = System.getenv("PLACETOPAY_" + n + "_SECRET");
            if (!login.matches("lab_[A-Za-z0-9_]{4,28}")) throw new IllegalStateException("PLACETOPAY_" + n + "_LOGIN debe ser lab_[A-Za-z0-9_] (max 32)");
            if (secret == null || !secret.startsWith("lab_") || secret.length() < 24 || secret.length() > 128)
                throw new IllegalStateException("PLACETOPAY_" + n + "_SECRET invalido (prefijo lab_, 24..128)");
            String url = System.getenv("PLACETOPAY_" + n + "_WEBHOOK_URL");
            if ((url == null || url.isBlank()) && base != null && !base.isBlank()) url = base.replaceAll("/+$", "") + "/" + n;
            if (url == null || url.isBlank()) throw new IllegalStateException("falta PLACETOPAY_" + n + "_WEBHOOK_URL o PLACETOPAY_WEBHOOK_URL");
            Map<String, String> cfg = new LinkedHashMap<>();
            cfg.put("secret_key", secret);
            if ("false".equalsIgnoreCase(System.getenv("PLACETOPAY_" + n + "_ACTIVE"))) cfg.put("active", "false");
            p.upsert(new MerchantProvisioner.Spec("mer_ptp_" + Crypto.sha256Hex(login).substring(0, 8),
                    System.getenv().getOrDefault("PLACETOPAY_" + n + "_NAME", "Sitio PlacetoPay demo " + n),
                    PtpAuth.PROFILE, null, null, login, cfg, url,
                    System.getenv().getOrDefault("PLACETOPAY_" + n + "_RETURN_HOSTS", "localhost,merchantsim,ptp-receiver")));
        }
    }

    /** Sin reintentos: la doc dice "una sola llamada por notificacion" aunque no haya respuesta, error o timeout. */
    @Override public long[] retryBackoffSeconds() { return new long[0]; }
    @Override public boolean delivered(int http) { return http >= 200 && http < 300; }

    @Override
    public Notification buildNotification(Merchant m, Map<String, String> cfg, NotificationEvent ev, int attempt) {
        Optional<ProviderRefs.Ref> ref = refs.forSession(PtpAuth.PROFILE, PtpService.KIND, ev.sessionId());
        if (ref.isEmpty() || cfg.get("secret_key") == null) return null; // sesion no creada por esta API
        boolean byMerchant = "merchant".equals(ref.get().data().get("cancelledBy"));
        // La fecha sale del instante del evento (estable aunque se llame varias veces) y es la MISMA que entra en la firma.
        PtpStatus st = PtpStatus.forSession(ev.status(), byMerchant, PtpStatus.fmt(Instant.ofEpochSecond(ev.created())));
        if (!st.isFinal()) return null;
        long requestId = Long.parseLong(ref.get().ref());
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("status", st.toMap());
        body.put("requestId", requestId);
        body.put("reference", ev.reference());
        body.put("signature", PtpSigner.notificationSignature(requestId, st.status(), st.date(), cfg.get("secret_key")));
        try {
            // URL de destino: SOLO la registrada del comercio (nunca la de la peticion).
            return new Notification(m.webhookUrl(), om.writeValueAsString(body), Map.of("Content-Type", "application/json"));
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) { throw new IllegalStateException(e); }
    }

    /** El estado en la URL de retorno es informativo (la doc: consultar la sesion). Cancelacion del usuario -> cancelUrl si existe. */
    @Override
    public Redirect redirectAfter(Merchant m, SessionRow s, Map<String, Object> view) {
        if ("CANCELLED".equals(s.status()) && s.cancelUrl() != null) return Redirect.get(s.cancelUrl(), Map.of());
        return Redirect.get(s.returnUrl(), Map.of());
    }
}
