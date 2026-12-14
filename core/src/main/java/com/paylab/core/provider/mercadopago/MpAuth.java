package com.paylab.core.provider.mercadopago;

import com.paylab.core.config.Props;
import com.paylab.core.merchant.Merchant;
import com.paylab.core.merchant.MerchantRepo;
import com.paylab.core.obs.Events;
import com.paylab.core.security.LabRequestFilter;
import com.paylab.core.security.RateLimiter;
import com.paylab.core.util.Crypto;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.slf4j.MDC;
import org.springframework.stereotype.Component;

/**
 * Autenticacion Bearer del perfil. Token de laboratorio: LAB-&lt;collector_id 6..12 digitos&gt;-&lt;32 hex&gt;.
 * El collector_id localiza al comercio; el token completo solo se guarda como SHA-256 y se compara en tiempo constante.
 * Llave publica (solo para card_tokens): LAB-PUB-&lt;collector_id&gt;-&lt;32 hex&gt;.
 */
@Component
class MpAuth {
    static final Pattern TOKEN = Pattern.compile("LAB-(\\d{6,12})-[0-9a-f]{32}");
    static final Pattern PUBKEY = Pattern.compile("LAB-PUB-(\\d{6,12})-[0-9a-f]{32}");
    private final MerchantRepo merchants; private final RateLimiter limiter; private final Props props;
    MpAuth(MerchantRepo m, RateLimiter l, Props p) { merchants = m; limiter = l; props = p; }

    private void ipLimit(String ip) {
        if (!limiter.allow("mp-ip:" + ip, Math.max(240, props.apiPerMin() * 2), 60_000)) {
            Events.log("rate_limited", "scope", "mercadopago_ip", "profile", "mercadopago");
            throw new MpException(429, "too_many_requests", "Too many requests", null);
        }
    }
    private MpException fail(HttpServletRequest req, String ip, MpException e) {
        Events.log("auth_failed", "profile", "mercadopago", "path", req.getRequestURI());
        if (!limiter.allow("mp-authfail:" + ip, 10, 60_000)) {
            Events.log("rate_limited", "scope", "mercadopago_auth_failures", "profile", "mercadopago");
            return new MpException(429, "too_many_requests", "Too many requests", null);
        }
        return e;
    }
    private Merchant accept(Merchant m) {
        MDC.put("merchant_id", m.id());
        if (!limiter.allow("mp-api:" + m.id(), props.apiPerMin(), 60_000)) {
            Events.log("rate_limited", "scope", "mercadopago_api", "profile", "mercadopago", "merchant_id", m.id());
            throw new MpException(429, "too_many_requests", "Too many requests", null);
        }
        return m;
    }

    Merchant bearer(HttpServletRequest req) {
        String ip = LabRequestFilter.clientIp(req);
        ipLimit(ip);
        String h = req.getHeader("Authorization");
        if (h == null || h.isBlank()) // la referencia oficial documenta 403 "blocked_by PolicyAgent" cuando falta el header
            throw fail(req, ip, new MpException(403, "forbidden", "At least one policy returned UNAUTHORIZED.", null));
        Optional<Merchant> m = Optional.empty();
        if (h.startsWith("Bearer ")) {
            String tok = h.substring(7).trim();
            Matcher x = TOKEN.matcher(tok);
            String hash = Crypto.sha256Hex(tok); // siempre se calcula: no distingue comercio inexistente por tiempo
            if (x.matches()) m = merchants.findByLookup("mercadopago", x.group(1)).filter(c -> Crypto.ctEquals(c.keyHash(), hash));
        }
        if (m.isEmpty()) throw fail(req, ip, new MpException(401, "unauthorized", "Invalid access token", null));
        Events.log("auth_ok", "profile", "mercadopago", "path", req.getRequestURI());
        return accept(m.get());
    }

    Merchant publicKey(HttpServletRequest req, String key) {
        String ip = LabRequestFilter.clientIp(req);
        ipLimit(ip);
        Optional<Merchant> m = Optional.empty();
        Matcher x = key == null ? null : PUBKEY.matcher(key);
        if (x != null && x.matches()) {
            m = merchants.findByLookup("mercadopago", x.group(1)).filter(c -> {
                Map<String, String> cfg = merchants.config(c);
                return Crypto.ctEquals(cfg.get("public_key"), key);
            });
        }
        if (m.isEmpty()) throw fail(req, ip, new MpException(401, "unauthorized", "Invalid public key", null));
        Events.log("auth_ok", "profile", "mercadopago", "path", req.getRequestURI());
        return accept(m.get());
    }
}
