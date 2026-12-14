package com.paylab.core.provider.paypal;

import com.paylab.core.config.Props;
import com.paylab.core.merchant.Merchant;
import com.paylab.core.merchant.MerchantRepo;
import com.paylab.core.obs.Events;
import com.paylab.core.security.LabRequestFilter;
import com.paylab.core.security.RateLimiter;
import com.paylab.core.util.Crypto;
import jakarta.servlet.http.HttpServletRequest;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.Base64;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Autenticacion del perfil: OAuth2 client_credentials (Basic client_id:secret -> Bearer opaco de vida corta).
 * Los tokens viven SOLO en memoria, indexados por su SHA-256 (el token en claro no se guarda), con expiracion y limpieza.
 * Decision de laboratorio: expires_in = 900 s (el ejemplo oficial muestra 31668/32400); configurable con PAYPAL_TOKEN_TTL_SECONDS.
 */
@Component
public class PaypalAuth {
    public static final String PROFILE = "paypal";
    public record Token(String merchantId, long expiresAtMs) {}
    private static final SecureRandom RNG = new SecureRandom();
    private static final int MAX_TOKENS_PER_MERCHANT = 50;

    private final ConcurrentHashMap<String, Token> tokens = new ConcurrentHashMap<>();
    private final MerchantRepo merchants; private final RateLimiter limiter; private final Props props;
    private final long ttlSeconds;

    public PaypalAuth(MerchantRepo m, RateLimiter l, Props p) {
        merchants = m; limiter = l; props = p;
        long t = 900;
        try { String e = System.getenv("PAYPAL_TOKEN_TTL_SECONDS"); if (e != null && !e.isBlank()) t = Math.max(5, Math.min(3600, Long.parseLong(e.trim()))); }
        catch (NumberFormatException ignored) { }
        ttlSeconds = t;
    }
    public long ttlSeconds() { return ttlSeconds; }

    /** Limite por IP comun a toda la API del perfil. */
    public void ipLimit(HttpServletRequest req) {
        String ip = LabRequestFilter.clientIp(req);
        if (!limiter.allow("paypal-ip:" + ip, Math.max(300, props.apiPerMin() * 2), 60_000)) {
            Events.log("rate_limited", "profile", PROFILE, "scope", "ip");
            throw PaypalException.rateLimited();
        }
    }

    /** POST /v1/oauth2/token: valida Basic y emite token. Devuelve la respuesta del proveedor. */
    public Map<String, Object> issue(HttpServletRequest req, String grantType) {
        ipLimit(req);
        String ip = LabRequestFilter.clientIp(req);
        if (!"client_credentials".equals(grantType)) {
            throw new OAuthError(400, "unsupported_grant_type", "Grant Type is NULL");
        }
        Optional<Merchant> m = Optional.empty();
        String h = req.getHeader("Authorization");
        if (h != null && h.regionMatches(true, 0, "Basic ", 0, 6) && h.length() < 1024) {
            try {
                String dec = new String(Base64.getDecoder().decode(h.substring(6).trim()), StandardCharsets.UTF_8);
                int i = dec.indexOf(':');
                if (i > 0) {
                    String id = dec.substring(0, i), secret = dec.substring(i + 1);
                    Optional<Merchant> cand = id.length() <= 128 ? merchants.findByLookup(PROFILE, id) : Optional.empty();
                    // Comparacion en tiempo constante; si el cliente no existe se compara contra un hash ficticio.
                    String expected = cand.map(Merchant::keyHash).orElse(Crypto.sha256Hex("lab-dummy"));
                    boolean ok = Crypto.ctEquals(expected, Crypto.sha256Hex(secret));
                    if (ok && cand.isPresent()) m = cand;
                }
            } catch (IllegalArgumentException ignored) { }
        }
        if (m.isEmpty()) {
            Events.log("auth_failed", "profile", PROFILE, "path", "/paypal/v1/oauth2/token");
            if (!limiter.allow("paypal-authfail:" + ip, 10, 60_000)) {
                Events.log("rate_limited", "profile", PROFILE, "scope", "auth_failures");
                throw new OAuthError(429, "rate_limited", "Too many failed attempts");
            }
            // Formato OAuth2 del endpoint token (NO VERIFICADO el literal oficial; ver ficha, decision de laboratorio).
            throw new OAuthError(401, "invalid_client", "Client Authentication failed");
        }
        Merchant mer = m.get();
        if (!limiter.allow("paypal-token:" + mer.id(), 60, 60_000)) {
            Events.log("rate_limited", "profile", PROFILE, "scope", "token", "merchant_id", mer.id());
            throw new OAuthError(429, "rate_limited", "Too many token requests");
        }
        long now = System.currentTimeMillis();
        sweep(now);
        long mine = tokens.values().stream().filter(t -> t.merchantId().equals(mer.id())).count();
        if (mine >= MAX_TOKENS_PER_MERCHANT) throw new OAuthError(429, "rate_limited", "Too many active tokens");
        byte[] r = new byte[48]; RNG.nextBytes(r);
        String tok = "A21AA" + Base64.getUrlEncoder().withoutPadding().encodeToString(r);
        tokens.put(Crypto.sha256Hex(tok), new Token(mer.id(), now + ttlSeconds * 1000));
        byte[] n = new byte[9]; RNG.nextBytes(n);
        Map<String, Object> out = new java.util.LinkedHashMap<>();
        out.put("scope", "https://uri.paypal.com/services/payments/payment/authcapture https://uri.paypal.com/services/payments/refund https://uri.paypal.com/services/payments/realtimepayment");
        out.put("access_token", tok); out.put("token_type", "Bearer");
        out.put("app_id", "APP-" + Crypto.sha256Hex(mer.id()).substring(0, 10).toUpperCase());
        out.put("expires_in", ttlSeconds);
        out.put("nonce", Instant.now().toString().replaceAll("\\.\\d+", "") + "_" + Base64.getUrlEncoder().withoutPadding().encodeToString(n));
        Events.log("auth_ok", "profile", PROFILE, "merchant_id", mer.id(), "grant", "client_credentials");
        return out;
    }

    /** Autentica una llamada a la API: Bearer vigente -> comercio. */
    public Merchant bearer(HttpServletRequest req) {
        ipLimit(req);
        String ip = LabRequestFilter.clientIp(req);
        String h = req.getHeader("Authorization");
        Merchant found = null;
        if (h != null && h.regionMatches(true, 0, "Bearer ", 0, 7) && h.length() < 512) {
            Token t = tokens.get(Crypto.sha256Hex(h.substring(7).trim()));
            if (t != null) {
                if (t.expiresAtMs() > System.currentTimeMillis()) found = merchants.find(t.merchantId()).filter(x -> PROFILE.equals(x.profile())).orElse(null);
            }
        }
        if (found == null) {
            Events.log("auth_failed", "profile", PROFILE, "path", req.getRequestURI());
            if (!limiter.allow("paypal-authfail:" + ip, 10, 60_000)) {
                Events.log("rate_limited", "profile", PROFILE, "scope", "auth_failures");
                throw PaypalException.rateLimited();
            }
            throw PaypalException.authFailure();
        }
        if (!limiter.allow("paypal:" + found.id(), props.apiPerMin(), 60_000)) {
            Events.log("rate_limited", "profile", PROFILE, "scope", "api", "merchant_id", found.id());
            throw PaypalException.rateLimited();
        }
        org.slf4j.MDC.put("merchant_id", found.id());
        return found;
    }

    @Scheduled(fixedDelay = 60_000)
    void sweepTask() { sweep(System.currentTimeMillis()); }
    void sweep(long now) { tokens.values().removeIf(t -> t.expiresAtMs() <= now); }
    int activeTokens() { return tokens.size(); }

    /** Error del endpoint token (formato OAuth2 {error, error_description}). */
    public static class OAuthError extends RuntimeException {
        public final int status; public final String error;
        public OAuthError(int status, String error, String description) { super(description); this.status = status; this.error = error; }
    }
}
