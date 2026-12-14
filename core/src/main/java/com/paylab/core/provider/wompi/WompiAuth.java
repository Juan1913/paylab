package com.paylab.core.provider.wompi;

import com.paylab.core.config.Props;
import com.paylab.core.merchant.Merchant;
import com.paylab.core.merchant.MerchantRepo;
import com.paylab.core.obs.Events;
import com.paylab.core.security.LabRequestFilter;
import com.paylab.core.security.RateLimiter;
import com.paylab.core.util.Crypto;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.stereotype.Component;

/**
 * Autenticacion del perfil wompi. Llaves de laboratorio: pub_lab_<32 hex> y prv_lab_<32 hex> (misma forma que pub_test_/prv_test_:
 * prefijo + 32 alfanumericos, sin separadores adicionales, para no romper SDKs que validen el formato general pub_/prv_).
 * Los 8 primeros hex de la llave son el id de comercio (no secreto) y sirven de lookup_key; el resto se compara en tiempo constante.
 * La llave privada solo se guarda como SHA-256.
 */
@Component
public class WompiAuth {
    public record Ctx(Merchant merchant, Map<String, String> cfg) {}
    static final Pattern PUB = Pattern.compile("^pub_lab_([0-9a-f]{8})[0-9a-f]{24}$");
    static final Pattern PRV = Pattern.compile("^prv_lab_([0-9a-f]{8})[0-9a-f]{24}$");

    private final MerchantRepo merchants; private final RateLimiter limiter; private final Props props;
    public WompiAuth(MerchantRepo m, RateLimiter l, Props p) { merchants = m; limiter = l; props = p; }

    /** Limite por IP antes de cualquier trabajo. */
    public String ip(HttpServletRequest req) {
        String ip = LabRequestFilter.clientIp(req);
        if (!limiter.allow("wompi:ip:" + ip, Math.max(300, props.apiPerMin() * 2), 60_000)) {
            Events.log("rate_limited", "profile", "wompi", "scope", "ip");
            throw WompiError.rateLimited();
        }
        return ip;
    }

    private void perMerchant(Merchant m) {
        if (!limiter.allow("wompi:mer:" + m.id(), props.apiPerMin(), 60_000)) {
            Events.log("rate_limited", "profile", "wompi", "scope", "merchant", "merchant_id", m.id());
            throw WompiError.rateLimited();
        }
    }

    private WompiError fail(HttpServletRequest req, String ip, String reason, WompiError e) {
        Events.log("auth_failed", "profile", "wompi", "path", req.getRequestURI(), "reason", reason);
        if (!limiter.allow("wompi:authfail:" + ip, 10, 60_000)) {
            Events.log("rate_limited", "profile", "wompi", "scope", "auth_failures");
            return WompiError.rateLimited();
        }
        return e;
    }

    /** Autentica por llave publica ya extraida (cabecera x-merchant-public-key o parametro public-key). Desconocida => 404. */
    public Ctx publicKey(HttpServletRequest req, String key) {
        String ip = ip(req);
        Matcher mt = key == null ? null : PUB.matcher(key);
        if (mt == null || !mt.matches()) throw fail(req, ip, "bad_public_key", WompiError.notFound());
        var m = merchants.findByLookup("wompi", mt.group(1));
        if (m.isEmpty()) throw fail(req, ip, "unknown_public_key", WompiError.notFound());
        var cfg = merchants.config(m.get());
        if (!Crypto.ctEquals(cfg.getOrDefault("public_key", ""), key)) throw fail(req, ip, "public_key_mismatch", WompiError.notFound());
        perMerchant(m.get());
        return new Ctx(m.get(), cfg);
    }

    /**
     * Autentica por Bearer llave privada. @param query true para GET de consulta: segun la doc oficial, sin autenticacion o con
     * llave publica (pub_*) la consulta responde 404; con una llave privada invalida, 401.
     */
    public Ctx privateKey(HttpServletRequest req, boolean query) {
        String ip = ip(req);
        String h = req.getHeader("Authorization");
        String key = h != null && h.startsWith("Bearer ") ? h.substring(7).trim() : null;
        if (query && (key == null || key.startsWith("pub_"))) throw fail(req, ip, "no_private_key", WompiError.notFound());
        Matcher mt = key == null ? null : PRV.matcher(key);
        if (mt == null || !mt.matches()) throw fail(req, ip, "bad_private_key", WompiError.unauthorized());
        var m = merchants.findByLookup("wompi", mt.group(1));
        if (m.isEmpty()) throw fail(req, ip, "unknown_private_key", WompiError.unauthorized());
        var cfg = merchants.config(m.get());
        if (!Crypto.ctEquals(cfg.getOrDefault("private_key_hash", ""), Crypto.sha256Hex(key)))
            throw fail(req, ip, "private_key_mismatch", WompiError.unauthorized());
        perMerchant(m.get());
        Events.log("auth_ok", "profile", "wompi", "path", req.getRequestURI(), "merchant_id", m.get().id());
        return new Ctx(m.get(), cfg);
    }
}
