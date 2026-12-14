package com.paylab.core.provider.transbank;

import com.paylab.core.config.Props;
import com.paylab.core.merchant.Merchant;
import com.paylab.core.merchant.MerchantRepo;
import com.paylab.core.obs.Events;
import com.paylab.core.security.LabRequestFilter;
import com.paylab.core.security.RateLimiter;
import com.paylab.core.util.Crypto;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Map;
import org.springframework.stereotype.Component;

/**
 * Autenticacion Transbank [DOC]: cabeceras Tbk-Api-Key-Id (codigo de comercio) y Tbk-Api-Key-Secret (llave secreta) en cada llamada.
 * La llave se guarda solo como SHA-256 (profile_config cifrado) y se compara en tiempo constante. Respuesta 401 {"error_message":"Not Authorized"}.
 * Limites por IP (antes de autenticar) y por comercio; los fallos de autenticacion tienen su propio contador por IP.
 */
@Component
public class TransbankAuth {
    // hash de una llave inexistente: se compara igual para no distinguir "comercio desconocido" por tiempo
    private static final String DUMMY = Crypto.sha256Hex("lab_tbk_dummy");
    private final MerchantRepo merchants; private final RateLimiter limiter; private final Props props;
    public TransbankAuth(MerchantRepo merchants, RateLimiter limiter, Props props) { this.merchants = merchants; this.limiter = limiter; this.props = props; }

    public Merchant authenticate(HttpServletRequest req) {
        String ip = LabRequestFilter.clientIp(req);
        if (!limiter.allow("tbk:ip:" + ip, Math.max(props.apiPerMin(), 1), 60_000)) {
            Events.log("rate_limited", "scope", "transbank_ip", "profile", TbkRules.PROFILE);
            throw new TbkException(429, "Too Many Requests");
        }
        String id = req.getHeader("Tbk-Api-Key-Id"), secret = req.getHeader("Tbk-Api-Key-Secret");
        Merchant m = null; String stored = DUMMY;
        if (id != null && TbkRules.validCommerceCode(id)) {
            m = merchants.findByLookup(TbkRules.PROFILE, id).orElse(null);
            if (m != null) {
                Map<String, String> cfg = merchants.config(m);
                stored = cfg.getOrDefault("secret_sha256", DUMMY);
            }
        }
        boolean ok = secret != null && !secret.isEmpty() && secret.length() <= 256
                & Crypto.ctEquals(Crypto.sha256Hex(secret), stored) & m != null;
        if (!ok) {
            Events.log("auth_failed", "profile", TbkRules.PROFILE, "reason", id == null || secret == null ? "missing_credentials" : "invalid_credentials", "src_ip", ip);
            if (!limiter.allow("tbk:authfail:" + ip, 20, 60_000)) {
                Events.log("rate_limited", "scope", "transbank_auth_failures", "profile", TbkRules.PROFILE);
                throw new TbkException(429, "Too Many Requests");
            }
            throw new TbkException(401, "Not Authorized");
        }
        if (!limiter.allow("tbk:m:" + m.id(), Math.max(props.apiPerMin(), 1), 60_000)) {
            Events.log("rate_limited", "scope", "transbank_merchant", "profile", TbkRules.PROFILE, "merchant_id", m.id());
            throw new TbkException(429, "Too Many Requests");
        }
        return m;
    }
}
