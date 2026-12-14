package com.paylab.core.provider.stripe;

import com.paylab.core.config.Props;
import com.paylab.core.merchant.Merchant;
import com.paylab.core.merchant.MerchantRepo;
import com.paylab.core.obs.Events;
import com.paylab.core.security.LabRequestFilter;
import com.paylab.core.security.RateLimiter;
import com.paylab.core.util.Crypto;
import jakarta.servlet.http.HttpServletRequest;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Map;
import java.util.Optional;
import org.slf4j.MDC;
import org.springframework.stereotype.Component;

/**
 * Autenticacion propia de Stripe: {@code Authorization: Bearer <clave>} o Basic (clave como usuario, contrasena vacia).
 * Tipos: sk_ (acceso total), rk_ (restringida; en el lab es de SOLO LECTURA), pk_ (publicable: no puede llamar a esta API,
 * salvo GET payment_intents con client_secret). Comparacion en tiempo constante sobre SHA-256 del secreto; el secreto nunca se registra.
 */
@Component
public class StripeAuth {
    public static final String API_VERSION = "2026-11-18.endive";
    private static final String ISSUE_DOC = "https://stripe.com/docs/api#authentication";

    public record Ctx(Merchant merchant, String keyType, String masked, String ip) {
        public void requireRead() {
            if (keyType.equals("pk")) throw pkError();
        }
        public void requireWrite() {
            if (keyType.equals("pk")) throw pkError();
            if (keyType.equals("rk")) throw new StripeError(403, "invalid_request_error", null,
                    "The provided key '" + masked + "' does not have the required permissions for this endpoint on account 'acct_lab'. "
                            + "Having the 'rak_checkout_session_write' permission would allow this request to continue.", null);
        }
        static StripeError pkError() {
            return new StripeError(401, "invalid_request_error", "secret_key_required",
                    "This API call cannot be made with a publishable API key. Please use a secret API key. You can find a list of your API keys at https://dashboard.stripe.com/account/apikeys.", null);
        }
    }

    private final MerchantRepo merchants; private final RateLimiter limiter; private final Props props;
    public StripeAuth(MerchantRepo m, RateLimiter l, Props p) { merchants = m; limiter = l; props = p; }

    public Ctx authenticate(HttpServletRequest req) {
        String ip = String.valueOf(LabRequestFilter.clientIp(req));
        if (!limiter.allow("stripe-ip:" + ip, props.apiPerMin() * 2, 60_000)) {
            Events.log("rate_limited", "profile", "stripe", "scope", "ip");
            throw rateLimited();
        }
        String raw = extractKey(req.getHeader("Authorization"));
        Optional<StripeKeys.Key> key = StripeKeys.parse(raw);
        Merchant found = null;
        if (key.isPresent()) {
            var m = merchants.findByLookup("stripe", key.get().id());
            if (m.isPresent()) {
                String expected = merchants.config(m.get()).get(key.get().type() + "_hash");
                // se calcula siempre el hash para no distinguir por tiempo "id desconocido" de "secreto incorrecto"
                if (Crypto.ctEquals(expected == null ? "" : expected, Crypto.sha256Hex(key.get().secret())) && expected != null) found = m.get();
            }
        }
        if (found == null) {
            Events.log("auth_failed", "profile", "stripe", "path", req.getRequestURI(), "reason", header(req) ? (key.isPresent() ? "bad_key" : "malformed") : "missing");
            if (!limiter.allow("stripe-authfail:" + ip, 10, 60_000)) { Events.log("rate_limited", "profile", "stripe", "scope", "auth_failures"); throw rateLimited(); }
            if (!header(req)) throw new StripeError(401, "invalid_request_error", null,
                    "You did not provide an API key. You need to provide your API key in the Authorization header, using Bearer auth (e.g. 'Authorization: Bearer YOUR_SECRET_KEY'). See " + ISSUE_DOC + " for details.", null);
            throw new StripeError(401, "invalid_request_error", null, "Invalid API Key provided: " + StripeKeys.mask(raw), null);
        }
        MDC.put("merchant_id", found.id());
        if (!limiter.allow("stripe:" + found.id(), props.apiPerMin(), 60_000)) {
            Events.log("rate_limited", "profile", "stripe", "scope", "merchant", "merchant_id", found.id());
            throw rateLimited();
        }
        Events.log("auth_ok", "profile", "stripe", "path", req.getRequestURI(), "key_type", key.get().type());
        return new Ctx(found, key.get().type(), StripeKeys.mask(raw), ip);
    }

    /** Stripe-Version: se fija la version emulada; otra distinta se rechaza (decision de laboratorio, ver ficha). */
    public static void checkVersion(HttpServletRequest req) {
        String v = req.getHeader("Stripe-Version");
        if (v != null && !v.equals("2026-11-18") && !v.equals(API_VERSION))
            throw StripeError.invalid("Invalid Stripe API version: " + StripeError.safe(v) + ". This lab only emulates " + API_VERSION + ".", null);
    }

    private static boolean header(HttpServletRequest r) { String h = r.getHeader("Authorization"); return h != null && !h.isBlank(); }

    private static String extractKey(String h) {
        if (h == null || h.length() > 512) return null;
        if (h.regionMatches(true, 0, "Bearer ", 0, 7)) return h.substring(7).trim();
        if (h.regionMatches(true, 0, "Basic ", 0, 6)) {
            try {
                String d = new String(Base64.getDecoder().decode(h.substring(6).trim()), StandardCharsets.UTF_8);
                int c = d.indexOf(':');
                if (c < 0) return d;
                return d.substring(c + 1).isEmpty() ? d.substring(0, c) : null; // contrasena debe ir vacia
            } catch (IllegalArgumentException e) { return null; }
        }
        return null;
    }
    private static StripeError rateLimited() {
        return new StripeError(429, "invalid_request_error", "rate_limit",
                "Too many requests hit the API too quickly. We recommend an exponential backoff of your requests.", null, Map.of("Stripe-Should-Retry", "true"));
    }
}
