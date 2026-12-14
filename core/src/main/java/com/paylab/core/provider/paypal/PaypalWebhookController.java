package com.paylab.core.provider.paypal;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.paylab.core.config.Props;
import com.paylab.core.merchant.Merchant;
import com.paylab.core.merchant.MerchantRepo;
import com.paylab.core.obs.Events;
import com.paylab.core.util.Crypto;
import jakarta.servlet.http.HttpServletRequest;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

/**
 * Certificado de laboratorio (PAYPAL-CERT-URL) y verificacion por postback (POST /v1/notifications/verify-webhook-signature).
 * El postback NO descarga la cert_url del cliente (anti-SSRF): solo acepta la URL de nuestro propio certificado y lo lee de memoria.
 */
@RestController
public class PaypalWebhookController {
    private static final Duration WINDOW = Duration.ofMinutes(15);   // endurecimiento de laboratorio (PayPal no documenta ventana)
    private final PaypalAuth auth; private final PaypalSigner signer; private final MerchantRepo merchants; private final ObjectMapper om;
    private final Set<String> certHosts = new LinkedHashSet<>();

    public PaypalWebhookController(PaypalAuth a, PaypalSigner s, MerchantRepo m, ObjectMapper om, Props props) {
        auth = a; signer = s; merchants = m; this.om = om;
        addHost(props.publicBaseUrl()); addHost(PaypalAdapter.certBase(props));
    }
    private void addHost(String u) { try { String h = URI.create(u).getHost(); if (h != null) certHosts.add(h); } catch (RuntimeException ignored) { } }

    @GetMapping("/paypal/certs/{file}")
    ResponseEntity<?> cert(HttpServletRequest req, @PathVariable String file) {
        auth.ipLimit(req);
        if (!file.endsWith(".pem") || !signer.knowsCert(file.substring(0, file.length() - 4))) throw PaypalException.notFound();
        return ResponseEntity.ok().contentType(MediaType.parseMediaType("application/x-pem-file")).body(signer.certPem());
    }

    @PostMapping("/paypal/v1/notifications/verify-webhook-signature")
    ResponseEntity<Map<String, Object>> verify(HttpServletRequest req, @RequestBody(required = false) byte[] raw) {
        Merchant m = auth.bearer(req);
        if (raw == null || raw.length == 0 || raw.length > 60_000) throw PaypalException.invalid(null, "MALFORMED_REQUEST_JSON", "The request JSON is not well formed.");
        Map<String, String> f = new HashMap<>(); byte[] eventSpan = null;
        try (JsonParser p = om.getFactory().createParser(raw)) {
            if (p.nextToken() != JsonToken.START_OBJECT) throw new IllegalArgumentException();
            while (p.nextToken() == JsonToken.FIELD_NAME) {
                String name = p.currentName(); JsonToken t = p.nextToken();
                if (name.equals("webhook_event")) {
                    if (t != JsonToken.START_OBJECT) throw new IllegalArgumentException();
                    int start = (int) p.currentTokenLocation().getByteOffset();
                    p.skipChildren();
                    int end = (int) p.currentLocation().getByteOffset();
                    eventSpan = Arrays.copyOfRange(raw, start, end);   // bytes EXACTOS tal como llegaron
                } else if (t == JsonToken.VALUE_STRING) f.put(name, p.getText());
                else p.skipChildren();
            }
        } catch (Exception e) { throw PaypalException.invalid(null, "MALFORMED_REQUEST_JSON", "The request JSON is not well formed."); }
        for (String k : new String[]{"auth_algo", "cert_url", "transmission_id", "transmission_sig", "transmission_time", "webhook_id"})
            if (!f.containsKey(k)) throw PaypalException.invalid("/" + k, "MISSING_REQUIRED_PARAMETER", "A required field / parameter is missing.");
        if (eventSpan == null) throw PaypalException.invalid("/webhook_event", "MISSING_REQUIRED_PARAMETER", "A required field / parameter is missing.");
        // Limites del esquema oficial: transmission_id <=50, transmission_sig <=500, cert_url <=500, webhook_id <=50 alfanumerico.
        if (f.get("transmission_id").length() > 50 || f.get("transmission_sig").length() > 500 || f.get("cert_url").length() > 500
                || f.get("webhook_id").length() > 50 || !f.get("webhook_id").matches("[A-Za-z0-9]+"))
            throw PaypalException.invalid(null, "INVALID_STRING_LENGTH", "A field exceeds the schema limits.");
        String reason = check(m, f, eventSpan);
        boolean ok = reason == null;
        Events.log(ok ? "paypal_webhook_verified" : "webhook_rejected_signature", "profile", "paypal", "merchant_id", m.id(), "channel", "postback", "reason", ok ? "ok" : reason);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("verification_status", ok ? "SUCCESS" : "FAILURE");
        return ResponseEntity.ok().contentType(MediaType.APPLICATION_JSON).body(out);
    }

    /** Devuelve null si la firma es valida; si no, un motivo corto para el log (nunca la firma). */
    private String check(Merchant m, Map<String, String> f, byte[] eventSpan) {
        if (!PaypalSigner.AUTH_ALGO.equals(f.get("auth_algo"))) return "auth_algo";
        String id = certIdOf(f.get("cert_url"));
        if (id == null || !signer.knowsCert(id)) return "cert_url";
        String wid = merchants.config(m).get("webhook_id");
        if (wid == null || !Crypto.ctEquals(wid, f.get("webhook_id"))) return "webhook_id";
        try { if (Duration.between(Instant.parse(f.get("transmission_time")), Instant.now()).abs().compareTo(WINDOW) > 0) return "time_window"; }
        catch (RuntimeException e) { return "time_format"; }
        // Cuerpo "exactamente como se recibio"; se tolera la re-serializacion compacta equivalente (decision de laboratorio).
        for (byte[] cand : candidates(eventSpan))
            if (PaypalSigner.verify(signer.publicKey(), f.get("transmission_sig"), f.get("transmission_id"), f.get("transmission_time"), wid, cand)) return null;
        return "signature";
    }
    private java.util.List<byte[]> candidates(byte[] span) {
        java.util.List<byte[]> l = new java.util.ArrayList<>(); l.add(span);
        try {
            JsonNode n = om.readTree(span);
            l.add(om.writeValueAsBytes(n));
            l.add(om.copy().enable(com.fasterxml.jackson.core.JsonGenerator.Feature.ESCAPE_NON_ASCII).writeValueAsString(n).getBytes(StandardCharsets.UTF_8));
        } catch (Exception ignored) { }
        return l;
    }
    /** Extrae el id de /paypal/certs/{id}.pem solo si el host es uno de los propios (nunca se descarga nada). */
    String certIdOf(String url) {
        try {
            URI u = URI.create(url);
            if (!("http".equals(u.getScheme()) || "https".equals(u.getScheme())) || u.getHost() == null || !certHosts.contains(u.getHost()) || u.getUserInfo() != null) return null;
            String path = u.getPath();
            if (path == null || !path.startsWith("/paypal/certs/") || !path.endsWith(".pem")) return null;
            return path.substring("/paypal/certs/".length(), path.length() - 4);
        } catch (RuntimeException e) { return null; }
    }
}
