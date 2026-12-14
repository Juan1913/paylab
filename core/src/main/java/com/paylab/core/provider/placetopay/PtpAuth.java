package com.paylab.core.provider.placetopay;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.paylab.core.config.Props;
import com.paylab.core.merchant.Merchant;
import com.paylab.core.merchant.MerchantRepo;
import com.paylab.core.obs.Events;
import com.paylab.core.security.RateLimiter;
import com.paylab.core.util.Crypto;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.Base64;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.MDC;
import org.springframework.stereotype.Component;

/**
 * Autenticacion {@code auth{login,tranKey,nonce,seed}} de WebCheckout (WS-Security UsernameToken Profile 1.1).
 *
 * <p>Codigos (docs.placetopay.dev/en/checkout/authentication): 100 ausente/mal formado, 101 login inexistente, 102 tranKey no coincide,
 * 103 seed fuera de ventana, 104 sitio inactivo, 107 UsernameToken mal definido. Respuesta: HTTP 401, FAILED, reason "401",
 * message "Authentication failed NNN" (ejemplo oficial del OpenAPI).
 *
 * <p>DECISIONES DE LABORATORIO (la doc no las define): ventana SIMETRICA de +-5 min; nonce reutilizado dentro de la ventana se
 * rechaza (anti-replay) con el codigo 102; el nonce solo se registra DESPUES de validar tranKey y seed (un atacante sin la clave
 * no puede llenar la cache); solo SHA-256 (el SDK historico usa SHA-1; aqui se rechaza). Cache en memoria (un solo nodo).
 */
@Component
public class PtpAuth {
    public static final String PROFILE = "placetopay";
    public static final Duration WINDOW = Duration.ofMinutes(5);
    static final int MAX_BODY = 64 * 1024, MAX_NONCES = 200_000;

    public record Authed(Merchant merchant, Map<String, String> cfg, JsonNode body) {}

    private final MerchantRepo merchants; private final RateLimiter limiter; private final Props props; private final ObjectMapper om;
    private final ConcurrentHashMap<String, Long> nonces = new ConcurrentHashMap<>();
    private volatile long lastPurge = 0;

    public PtpAuth(MerchantRepo merchants, RateLimiter limiter, Props props, ObjectMapper om) {
        this.merchants = merchants; this.limiter = limiter; this.props = props;
        // Parser estricto: claves duplicadas ({"auth":..,"auth":..}) se rechazan; decimales exactos para montos.
        this.om = om.copy().enable(com.fasterxml.jackson.core.JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
                .enable(com.fasterxml.jackson.databind.DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS);
    }

    public Authed authenticate(String contentType, byte[] rawBody, String ip) { return authenticate(contentType, rawBody, ip, Instant.now()); }

    Authed authenticate(String contentType, byte[] rawBody, String ip, Instant now) {
        if (!limiter.allow("ptp-ip:" + ip, Math.max(300, props.apiPerMin() * 2), 60_000)) {
            Events.log("rate_limited", "profile", PROFILE, "scope", "ip");
            throw new PtpException(429, PtpStatus.failed("429", "Too many requests"));
        }
        // Sin Content-Type JSON la doc responde "Malformed authentication".
        if (contentType == null || !contentType.toLowerCase().startsWith("application/json"))
            throw fail(ip, "malformed_content_type", "Malformed authentication");
        if (rawBody == null || rawBody.length == 0 || rawBody.length > MAX_BODY) throw fail(ip, "body_size", "Malformed authentication");
        JsonNode root;
        try { root = om.readTree(rawBody); } catch (java.io.IOException e) { throw fail(ip, "invalid_json", "Malformed authentication"); }
        if (root == null || !root.isObject()) throw fail(ip, "body_not_object", "Malformed authentication");
        JsonNode a = root.get("auth");
        if (a == null || !a.isObject()) throw code(ip, 100, "auth_missing");
        String login = txt(a, "login", 32), tran = txt(a, "tranKey", 64), nonce = txt(a, "nonce", 255), seed = txt(a, "seed", 35);
        if (login == null || tran == null || nonce == null || seed == null) throw code(ip, 107, "auth_malformed");
        byte[] raw;
        try { raw = Base64.getDecoder().decode(nonce); } catch (IllegalArgumentException e) { throw code(ip, 107, "nonce_not_base64"); }
        if (raw.length == 0) throw code(ip, 107, "nonce_empty");

        var found = merchants.findByLookup(PROFILE, login);
        if (found.isEmpty()) {
            PtpSigner.tranKey(raw, seed, "lab-dummy-secret"); // iguala el costo de calculo con el caso "login existe"
            throw code(ip, 101, "login_unknown");
        }
        Merchant m = found.get();
        Map<String, String> cfg = merchants.config(m);
        String secret = cfg.get("secret_key");
        if (secret == null || secret.isEmpty()) throw code(ip, 101, "no_secret");
        if ("false".equals(cfg.get("active"))) { Events.log("auth_failed", "profile", PROFILE, "code", 104, "merchant_id", m.id()); throw denied(ip, 104); }

        // Comparacion en tiempo constante del tranKey (Base64 ASCII).
        byte[] expected = PtpSigner.tranKey(raw, seed, secret).getBytes(StandardCharsets.UTF_8);
        if (!MessageDigest.isEqual(expected, tran.getBytes(StandardCharsets.UTF_8))) {
            Events.log("auth_failed", "profile", PROFILE, "code", 102, "reason", "trankey_mismatch", "merchant_id", m.id());
            throw denied(ip, 102);
        }
        Instant seedAt;
        try { seedAt = OffsetDateTime.parse(seed).toInstant(); } catch (DateTimeParseException e) { seedAt = null; }
        if (seedAt == null || Duration.between(seedAt, now).abs().compareTo(WINDOW) > 0) {
            Events.log("auth_failed", "profile", PROFILE, "code", 103, "reason", "seed_out_of_window", "merchant_id", m.id());
            throw denied(ip, 103);
        }
        // Anti-replay (endurecimiento de laboratorio). Vigencia: hasta seed + ventana (+1 min de margen).
        String nk = Crypto.sha256Hex(login + "|" + nonce);
        long expiry = Math.max(now.toEpochMilli(), seedAt.toEpochMilli()) + WINDOW.toMillis() + 60_000;
        purge(now.toEpochMilli());
        if (nonces.size() >= MAX_NONCES) { Events.log("rate_limited", "profile", PROFILE, "scope", "nonce_cache"); throw new PtpException(429, PtpStatus.failed("429", "Too many requests")); }
        Long prev = nonces.putIfAbsent(nk, expiry);
        if (prev != null && prev > now.toEpochMilli()) {
            Events.log("auth_failed", "profile", PROFILE, "code", 102, "reason", "nonce_replay", "merchant_id", m.id());
            throw denied(ip, 102);
        }
        if (prev != null) nonces.put(nk, expiry);

        MDC.put("merchant_id", m.id());
        if (!limiter.allow("ptp:" + m.id(), props.apiPerMin(), 60_000)) {
            Events.log("rate_limited", "profile", PROFILE, "scope", "api", "merchant_id", m.id());
            throw new PtpException(429, PtpStatus.failed("429", "Too many requests"));
        }
        Events.log("auth_ok", "profile", PROFILE, "merchant_id", m.id());
        return new Authed(m, cfg, root);
    }

    private static String txt(JsonNode n, String f, int max) {
        JsonNode v = n.get(f);
        if (v == null || !v.isTextual()) return null;
        String s = v.asText();
        return s.isEmpty() || s.length() > max ? null : s;
    }
    private void purge(long nowMs) {
        if (nowMs - lastPurge < 30_000) return;
        lastPurge = nowMs;
        nonces.entrySet().removeIf(e -> e.getValue() <= nowMs);
    }
    /** Cuenta el fallo para el bloqueo por IP (10 fallos/min -> 429), como el filtro de la API generica. */
    private PtpException denied(String ip, int c) {
        if (!limiter.allow("ptp-authfail:" + ip, 10, 60_000)) {
            Events.log("rate_limited", "profile", PROFILE, "scope", "auth_failures");
            return new PtpException(429, PtpStatus.failed("429", "Too many requests"));
        }
        return authFailed(c);
    }
    private PtpException code(String ip, int c, String reason) {
        Events.log("auth_failed", "profile", PROFILE, "code", c, "reason", reason);
        return denied(ip, c);
    }
    private PtpException fail(String ip, String reason, String message) {
        Events.log("auth_failed", "profile", PROFILE, "code", 100, "reason", reason);
        PtpException d = denied(ip, 100);
        return d.http == 429 ? d : new PtpException(401, PtpStatus.failed("401", message));
    }
    static PtpException authFailed(int c) { return new PtpException(401, PtpStatus.failed("401", "Authentication failed " + c)); }
}
