package com.paylab.core.provider;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.paylab.core.merchant.Merchant;
import com.paylab.core.util.Crypto;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.stereotype.Component;

/** Perfil Generico: contrato propio (docs/contracts/generic-v1.md). Firma: Lab-Signature t=..,v1=HMAC_SHA256(whsec, t.cuerpo). */
@Component
public class GenericAdapter implements ProviderAdapter {
    private final ObjectMapper om;
    public GenericAdapter(ObjectMapper om) { this.om = om; }
    @Override public String profile() { return "generic"; }

    @Override
    public void provision(MerchantProvisioner p) {
        for (int n = 1; n <= 9; n++) {
            String key = System.getenv("MERCHANT_" + n + "_KEY");
            if (key == null || key.isBlank()) continue;
            if (!key.startsWith("lab_sk_")) throw new IllegalStateException("MERCHANT_" + n + "_KEY debe empezar por lab_sk_");
            String[] k = key.substring(7).split("_", 2);
            if (k.length != 2 || !k[0].matches("[0-9a-f]{8}") || k[1].length() < 16)
                throw new IllegalStateException("MERCHANT_" + n + "_KEY con formato invalido");
            String whsec = System.getenv("MERCHANT_" + n + "_WHSEC"), url = System.getenv("MERCHANT_" + n + "_WEBHOOK_URL");
            if (whsec == null || url == null) throw new IllegalStateException("faltan WHSEC/WEBHOOK_URL del comercio " + n);
            p.upsert(new MerchantProvisioner.Spec("mer_" + k[0], System.getenv().getOrDefault("MERCHANT_" + n + "_NAME", "Comercio demo " + n),
                    "generic", k[0], Crypto.sha256Hex(k[1]), null, Map.of("webhook_secret", whsec), url,
                    System.getenv().getOrDefault("MERCHANT_" + n + "_RETURN_HOSTS", "localhost,merchantsim")));
        }
    }

    @Override
    public Notification buildNotification(Merchant m, Map<String, String> cfg, NotificationEvent ev, int attempt) {
        try {
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("session_id", ev.sessionId()); data.put("reference", ev.reference()); data.put("status", ev.status());
            data.put("amount", ev.amount()); data.put("currency", ev.currency());
            String body = om.writeValueAsString(Map.of("id", ev.id(), "type", ev.type(), "created", ev.created(), "data", data));
            String t = String.valueOf(Instant.now().getEpochSecond());
            String sig = "t=" + t + ",v1=" + Crypto.hmacHex(cfg.get("webhook_secret").getBytes(StandardCharsets.UTF_8), t + "." + body);
            return new Notification(m.webhookUrl(), body, Map.of("Content-Type", "application/json", "Lab-Event-Id", ev.id(),
                    "Lab-Delivery-Attempt", String.valueOf(attempt), "Lab-Signature", sig));
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) { throw new IllegalStateException(e); }
    }
}
