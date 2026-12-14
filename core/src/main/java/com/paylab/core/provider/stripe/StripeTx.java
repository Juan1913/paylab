package com.paylab.core.provider.stripe;

import com.paylab.core.config.Props;
import com.paylab.core.merchant.Merchant;
import com.paylab.core.obs.Events;
import com.paylab.core.provider.ProviderRefs;
import com.paylab.core.security.ApiException;
import com.paylab.core.session.SessionService;
import com.paylab.core.util.Crypto;
import com.paylab.core.vault.Vault;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/** Operaciones de escritura, cada una atomica (sesion canonica + referencias Stripe + registro de idempotencia en una transaccion). */
@Component
public class StripeTx {
    public record Out(int status, String body, boolean replayed) {}
    public record Idem(String refKey, String hash) {}

    private final SessionService sessions; private final ProviderRefs refs; private final JdbcClient db;
    private final StripeViews views; private final Vault vault; private final Props props;
    public StripeTx(SessionService s, ProviderRefs r, JdbcClient db, StripeViews v, Vault vault, Props p) {
        sessions = s; refs = r; this.db = db; views = v; this.vault = vault; props = p;
    }

    @Transactional
    public Out create(Merchant m, StripeParams.Parsed p, Idem idem) {
        String csId = Crypto.id("cs_test_") + Crypto.id("").toUpperCase(java.util.Locale.ROOT);   // ids opacos, no secuenciales
        String piId = "pi_" + Crypto.id("").toUpperCase(java.util.Locale.ROOT).substring(0, 24);
        String success = p.successRaw().replace(StripeParams.PLACEHOLDER, csId);
        Map<String, Object> created;
        try {
            // Clave de idempotencia interna propia: la idempotencia de Stripe (255 car., 24 h, 400 si cambian parametros) se resuelve arriba.
            created = sessions.create(m, "stx-" + Crypto.id(""), new SessionService.CreateReq(csId, p.amount(), p.currency().toUpperCase(java.util.Locale.ROOT), success, p.cancelUrl())).body();
        } catch (ApiException e) {
            throw StripeError.invalid("url_invalid", "Invalid URL in success_url or cancel_url.", "success_url");
        }
        String sesId = (String) created.get("id");
        // [LAB] expires_at de Stripe (30 min a 24 h): SessionService fija 30 min; se ajusta aqui, dentro de la misma transaccion.
        db.sql("UPDATE payment_sessions SET expires_at = to_timestamp(?) WHERE id=? AND merchant_id=?").params(p.expiresAt(), sesId, m.id()).update();

        List<Map<String, Object>> li = new ArrayList<>(); int i = 0;
        for (var it : p.items()) {
            Map<String, Object> x = new LinkedHashMap<>();
            x.put("id", StripeViews.derivedId("li_", csId + ":" + i++)); x.put("name", it.name()); x.put("unit_amount", it.unitAmount()); x.put("quantity", it.quantity());
            li.add(x);
        }
        Map<String, String> d = new LinkedHashMap<>();
        d.put("success_url", p.successRaw()); if (p.cancelUrl() != null) d.put("cancel_url", p.cancelUrl());
        if (p.clientRef() != null) d.put("client_reference_id", p.clientRef());
        if (p.email() != null) d.put("customer_email", p.email());
        if (p.locale() != null) d.put("locale", p.locale());
        if (p.threeDs() != null) d.put("request_3ds", p.threeDs());
        d.put("metadata", StripeJson.write(p.metadata())); d.put("line_items", StripeJson.write(li));
        refs.put("stripe", "cs", csId, sesId, m.id(), d);
        refs.put("stripe", "pi", piId, sesId, m.id(), Map.of("client_secret_enc", vault.encrypt(piId + "_secret_" + Crypto.id("") + Crypto.id(""))));
        Events.log("stripe_session_created", "session_id", sesId, "checkout_session", csId, "merchant_id", m.id(), "amount", p.amount(), "currency", p.currency());

        var row = sessions.find(sesId, m.id()).orElseThrow();
        String body = StripeJson.write(views.session(row.status(), row, refs.find("stripe", "cs", csId, m.id()).orElseThrow(),
                refs.find("stripe", "pi", piId, m.id()).orElseThrow(), (String) created.get("checkout_url"), false));
        return store(m, idem, sesId, new Out(200, body, false));
    }

    @Transactional
    public Out expire(Merchant m, ProviderRefs.Ref cs, Idem idem) {
        var row = sessions.find(cs.sessionId(), m.id()).orElseThrow(() -> StripeError.noSuch("checkout.session", cs.ref()));
        boolean open = List.of("CREATED", "PENDING_AUTH", "THREEDS_REQUIRED").contains(row.status());
        if (!open || !sessions.finalizeSession(row, "EXPIRED", "payment.expired"))
            throw StripeError.invalid("Only Checkout Sessions with a status in ['open'] can be expired.", null);
        Events.log("stripe_session_expired", "session_id", row.id(), "checkout_session", cs.ref(), "merchant_id", m.id());
        var after = sessions.find(row.id(), m.id()).orElseThrow();
        var pi = refs.forSession("stripe", "pi", row.id()).orElseThrow();
        return store(m, idem, row.id(), new Out(200, StripeJson.write(views.session(after.status(), after, cs, pi, null, false)), false));
    }

    private Out store(Merchant m, Idem idem, String sessionId, Out out) {
        if (idem != null) refs.put("stripe", "idem", idem.refKey(), sessionId, m.id(), Map.of("hash", idem.hash(),
                "status", String.valueOf(out.status()), "body", out.body(), "created", String.valueOf(Instant.now().getEpochSecond())));
        return out;
    }
}
