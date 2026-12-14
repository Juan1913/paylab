package com.paylab.core.security;

import com.paylab.core.config.Props;
import com.paylab.core.merchant.Merchant;
import com.paylab.core.merchant.MerchantRepo;
import com.paylab.core.obs.Events;
import com.paylab.core.util.Crypto;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.Optional;
import org.slf4j.MDC;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/** Autenticacion de la API de comercio: Bearer lab_sk_<keyid>_<secreto>. El secreto solo se guarda como SHA-256. */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 10)
public class ApiAuthFilter extends OncePerRequestFilter {
    private final MerchantRepo merchants; private final RateLimiter limiter; private final Props props;
    public ApiAuthFilter(MerchantRepo m, RateLimiter l, Props p) { merchants = m; limiter = l; props = p; }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest r) { return !r.getRequestURI().startsWith("/v1/"); }

    @Override
    protected void doFilterInternal(HttpServletRequest req, HttpServletResponse res, FilterChain chain)
            throws ServletException, IOException {
        String ip = LabRequestFilter.clientIp(req);
        String h = req.getHeader("Authorization");
        Optional<Merchant> m = Optional.empty();
        if (h != null && h.startsWith("Bearer lab_sk_")) {
            String[] p = h.substring("Bearer lab_sk_".length()).split("_", 2);
            if (p.length == 2 && p[0].matches("[0-9a-f]{8}") && p[1].length() >= 16 && p[1].length() <= 128) {
                m = merchants.findByKeyId(p[0]).filter(x -> Crypto.ctEquals(x.keyHash(), Crypto.sha256Hex(p[1])));
            }
        }
        if (m.isEmpty()) {
            Events.log("auth_failed", "path", req.getRequestURI());
            if (!limiter.allow("authfail-block:" + ip, 10, 60_000)) {
                Events.log("rate_limited", "scope", "auth_failures");
                deny(res, 429, "rate_limited", "demasiados intentos"); return;
            }
            deny(res, 401, "unauthorized", "credenciales invalidas"); return;
        }
        Merchant mer = m.get();
        MDC.put("merchant_id", mer.id());
        if (!limiter.allow("api:" + mer.id(), props.apiPerMin(), 60_000)) {
            Events.log("rate_limited", "scope", "api", "merchant_id", mer.id());
            res.setHeader("Retry-After", "30"); deny(res, 429, "rate_limited", "limite de peticiones"); return;
        }
        req.setAttribute("merchant", mer);
        Events.log("auth_ok", "path", req.getRequestURI());
        chain.doFilter(req, res);
    }
    private static void deny(HttpServletResponse res, int s, String code, String msg) throws IOException {
        res.setStatus(s); res.setContentType("application/json");
        res.getWriter().write("{\"error\":{\"code\":\"" + code + "\",\"message\":\"" + msg + "\"}}");
    }
}
