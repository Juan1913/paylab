package com.paylab.core.provider.stripe;

import com.paylab.core.merchant.Merchant;
import com.paylab.core.obs.Events;
import com.paylab.core.provider.ProviderRefs;
import com.paylab.core.session.SessionService;
import com.paylab.core.util.Crypto;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import org.springframework.stereotype.Service;

/** Logica de la API: idempotencia de Stripe (solo POST, clave de hasta 255 car., retencion 24 h) y consultas con aislamiento por comercio. */
@Service
public class StripeService {
    static final long IDEM_TTL_SECONDS = 24 * 3600;
    private final StripeTx tx; private final ProviderRefs refs; private final SessionService sessions;
    private final ConcurrentHashMap<String, Boolean> inFlight = new ConcurrentHashMap<>();
    public StripeService(StripeTx tx, ProviderRefs refs, SessionService sessions) { this.tx = tx; this.refs = refs; this.sessions = sessions; }

    public StripeTx.Out createSession(Merchant m, Map<String, Object> params, String idemKey) {
        StripeParams.Parsed p = StripeParams.parse(params, m, Instant.now().getEpochSecond());   // errores de validacion: no se guardan
        return idempotent(m, idemKey, "POST /v1/checkout/sessions", params, idem -> tx.create(m, p, idem));
    }

    public StripeTx.Out expireSession(Merchant m, String csId, String idemKey) {
        ProviderRefs.Ref cs = lookup(m, "cs", csId, "checkout.session");
        return idempotent(m, idemKey, "POST /v1/checkout/sessions/" + csId + "/expire", Map.of(), idem -> tx.expire(m, cs, idem));
    }

    /** Referencia externa DENTRO del comercio. Un objeto de otro comercio responde exactamente igual que uno inexistente. */
    public ProviderRefs.Ref lookup(Merchant m, String kind, String id, String object) {
        var r = refs.find("stripe", kind, id, m.id());
        if (r.isEmpty()) {
            Events.log("session_not_found", "profile", "stripe", "object_id", StripeError.safe(id),
                    "scope", refs.findAny("stripe", kind, id).isPresent() ? "other_merchant" : "unknown");
            throw StripeError.noSuch(object, id);
        }
        return r.get();
    }

    public ProviderRefs.Ref byTarget(String sessionId, String kind) {
        return refs.forSession("stripe", kind, sessionId).orElseThrow(() -> new IllegalStateException("referencia Stripe ausente"));
    }

    public com.paylab.core.session.SessionRow row(Merchant m, ProviderRefs.Ref ref) {
        return sessions.find(ref.sessionId(), m.id()).orElseThrow(() -> StripeError.noSuch("checkout.session", ref.ref()));
    }

    private StripeTx.Out idempotent(Merchant m, String key, String op, Map<String, Object> params, Function<StripeTx.Idem, StripeTx.Out> fn) {
        if (key == null) return fn.apply(null);
        String hash = Crypto.sha256Hex(op + "\n" + String.join("&", StripeForm.flatten(params)));
        String refKey = m.id() + ":" + Crypto.sha256Hex(key);
        // Peticion concurrente con la misma clave: 409 (no se guarda resultado, se puede reintentar).
        if (inFlight.putIfAbsent(refKey, Boolean.TRUE) != null) {
            Events.log("stripe_idempotency_in_use", "merchant_id", m.id());
            throw new StripeError(409, "invalid_request_error", "idempotency_key_in_use",
                    "There is currently another in-flight request with the same Idempotency-Key.", null, Map.of("Stripe-Should-Retry", "true"));
        }
        try {
            var prev = refs.find("stripe", "idem", refKey, m.id());
            if (prev.isPresent()) {
                Map<String, String> d = prev.get().data();
                if (Instant.now().getEpochSecond() - Long.parseLong(d.get("created")) < IDEM_TTL_SECONDS) {
                    if (!Crypto.ctEquals(d.get("hash"), hash)) {
                        Events.log("stripe_idempotency_conflict", "merchant_id", m.id());
                        throw new StripeError(400, "idempotency_error", null,
                                "Keys for idempotent requests can only be used with the same parameters they were first used with. Try using a key other than '"
                                        + StripeError.safe(key) + "' if you meant to execute a different request.", null);
                    }
                    Events.log("stripe_idempotent_replay", "merchant_id", m.id());
                    return new StripeTx.Out(Integer.parseInt(d.get("status")), d.get("body"), true);
                }
            }
            return fn.apply(new StripeTx.Idem(refKey, hash));
        } finally { inFlight.remove(refKey); }
    }
}
