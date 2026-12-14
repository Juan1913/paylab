package com.paylab.core.checkout;

import com.paylab.core.authorizer.AcquirerClient;
import com.paylab.core.config.Props;
import com.paylab.core.fraud.FraudService;
import com.paylab.core.ledger.LedgerService;
import com.paylab.core.obs.Events;
import com.paylab.core.session.SessionRow;
import com.paylab.core.session.SessionService;
import com.paylab.core.util.Crypto;
import com.paylab.core.util.Luhn;
import com.paylab.core.vault.CardVault;
import java.time.YearMonth;
import java.util.Optional;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

@Service
public class CheckoutService {
    public enum Next { FORM_ERROR, THREEDS, DONE }
    public record Outcome(Next next, String message, com.paylab.core.provider.Redirect redirect) {}
    private static final String OTP = "123456"; // ACS simulado: OTP fijo de laboratorio

    private final SessionService sessions; private final CardVault vault; private final AcquirerClient acq;
    private final FraudService fraud; private final LedgerService ledger; private final JdbcClient db; private final Props props;
    private final com.paylab.core.merchant.MerchantRepo merchants; private final com.paylab.core.provider.ProviderRegistry registry;
    public CheckoutService(SessionService s, CardVault v, AcquirerClient a, FraudService f, LedgerService l, JdbcClient db, Props p,
                           com.paylab.core.merchant.MerchantRepo mr, com.paylab.core.provider.ProviderRegistry pr) {
        sessions = s; vault = v; acq = a; fraud = f; ledger = l; this.db = db; props = p; merchants = mr; registry = pr;
    }

    public Optional<SessionRow> authorized(String id, String token) {
        if (token == null || !Crypto.ctEquals(sessions.checkoutToken(id), token)) return Optional.empty();
        return sessions.findAny(id);
    }

    public Outcome pay(SessionRow s, String panRaw, String exp, String cvv, String name, String ip, String ua) {
        String pan = panRaw == null ? "" : panRaw.replaceAll("[ -]", "");
        int m = 0, y = 0; boolean fmt = exp != null && exp.matches("\\d{2}/\\d{2}");
        if (fmt) { m = Integer.parseInt(exp.substring(0, 2)); y = 2000 + Integer.parseInt(exp.substring(3)); }
        boolean cvvOk = cvv != null && cvv.matches("\\d{3,4}");
        if (!s.open()) return done(s);
        if (!Luhn.valid(pan) || !fmt || m < 1 || m > 12 || !cvvOk || name == null || name.isBlank() || name.length() > 60) {
            attempt(s, null, ip, ua, "invalid_input", null, null, null);
            Events.log("attempt_invalid_input", "session_id", s.id());
            return new Outcome(Next.FORM_ERROR, "Revisa los datos de la tarjeta.", null);
        }
        if (YearMonth.of(y, m).isBefore(YearMonth.now())) return new Outcome(Next.FORM_ERROR, "La tarjeta esta vencida.", null);
        int tries = db.sql("SELECT count(*) FROM payment_attempts WHERE session_id=? AND result IN ('error','invalid_input')").param(s.id()).query(Integer.class).single();
        if (tries >= props.maxAttempts() + 2) { sessions.finalizeSession(s, "ERROR", null); return done(sessions.findAny(s.id()).orElse(s)); }

        var tok = vault.tokenize(pan, m, y);
        var rule = fraud.evaluate(s.id(), ip, tok.fingerprint());
        String attemptId = attempt(s, tok, ip, ua, rule.isPresent() ? "blocked" : "pending", rule.isPresent() ? "FR" : null, null, null);
        if (rule.isPresent()) {
            sessions.finalizeSession(s, "DECLINED", "payment.declined");
            return done(sessions.findAny(s.id()).orElse(s));
        }
        db.sql("UPDATE payment_sessions SET status='PENDING_AUTH', updated_at=now() WHERE id=? AND status='CREATED'").param(s.id()).update();
        Events.log("attempt_started", "session_id", s.id(), "attempt_id", attemptId, "bin", tok.bin(), "last4", tok.last4(), "brand", tok.brand());
        var r = acq.authorize(s.merchantId(), pan, m, y, s.amount(), s.currency(), stan(attemptId), "none");
        return apply(s, attemptId, r, "none");
    }

    public Outcome threeDs(SessionRow s, String otp) {
        var a = db.sql("SELECT id, token, otp_tries FROM payment_attempts WHERE session_id=? AND result='threeds_required' ORDER BY created_at DESC LIMIT 1")
                .param(s.id()).query((rs, i) -> new Object[]{rs.getString(1), rs.getString(2), rs.getInt(3)}).optional();
        if (a.isEmpty() || !s.status().equals("THREEDS_REQUIRED")) return done(s);
        String attemptId = (String) a.get()[0]; int tries = (Integer) a.get()[2] + 1;
        db.sql("UPDATE payment_attempts SET otp_tries=? WHERE id=?").params(tries, attemptId).update();
        if (!Crypto.ctEquals(OTP, otp == null ? "" : otp)) {
            Events.log("three_ds_failed_otp", "session_id", s.id(), "attempt_id", attemptId, "tries", tries);
            if (tries >= 3) {
                db.sql("UPDATE payment_attempts SET result='declined', three_ds='challenge_failed', response_code='3F' WHERE id=?").param(attemptId).update();
                sessions.finalizeSession(s, "DECLINED", "payment.declined");
                return done(sessions.findAny(s.id()).orElse(s));
            }
            return new Outcome(Next.THREEDS, "Codigo incorrecto (" + tries + "/3).", null);
        }
        var c = vault.detokenize((String) a.get()[1]);
        var r = acq.authorize(s.merchantId(), c.pan(), c.expMonth(), c.expYear(), s.amount(), s.currency(), stan(attemptId), "challenge_ok");
        return apply(s, attemptId, r, "challenge_ok");
    }

    private Outcome apply(SessionRow s, String attemptId, AcquirerClient.Response r, String threeDs) {
        switch (r.code()) {
            case "00" -> {
                db.sql("UPDATE payment_attempts SET result='approved', response_code=?, auth_code=?, rrn=?, three_ds=? WHERE id=?")
                  .params(r.code(), r.authCode(), r.rrn(), threeDs.equals("challenge_ok") ? "challenge_ok" : "none", attemptId).update();
                if (sessions.finalizeSession(s, "APPROVED", "payment.approved")) ledger.recordApproval(s.id(), s.merchantId(), s.amount(), s.currency());
                Events.log("attempt_result", "session_id", s.id(), "attempt_id", attemptId, "result", "approved", "code", r.code());
            }
            case "1A" -> {
                db.sql("UPDATE payment_attempts SET result='threeds_required', response_code='1A', three_ds='challenge' WHERE id=?").param(attemptId).update();
                db.sql("UPDATE payment_sessions SET status='THREEDS_REQUIRED', updated_at=now() WHERE id=? AND status='PENDING_AUTH'").param(s.id()).update();
                Events.log("three_ds_challenge", "session_id", s.id(), "attempt_id", attemptId);
                return new Outcome(Next.THREEDS, null, null);
            }
            case "91", "96" -> {
                db.sql("UPDATE payment_attempts SET result='error', response_code=? WHERE id=?").params(r.code(), attemptId).update();
                db.sql("UPDATE payment_sessions SET status='CREATED', updated_at=now() WHERE id=? AND status='PENDING_AUTH'").param(s.id()).update();
                Events.log("attempt_result", "session_id", s.id(), "attempt_id", attemptId, "result", "error", "code", r.code());
                return new Outcome(Next.FORM_ERROR, "Servicio no disponible, intenta de nuevo.", null);
            }
            default -> {
                db.sql("UPDATE payment_attempts SET result='declined', response_code=? WHERE id=?").params(r.code(), attemptId).update();
                sessions.finalizeSession(s, "DECLINED", "payment.declined");
                Events.log("attempt_result", "session_id", s.id(), "attempt_id", attemptId, "result", "declined", "code", r.code());
            }
        }
        return done(sessions.findAny(s.id()).orElse(s));
    }

    public Outcome cancelByCustomer(SessionRow s) {
        sessions.finalizeSession(s, "CANCELLED", "payment.cancelled");
        return done(sessions.findAny(s.id()).orElse(s));
    }

    /** El estado en la URL de retorno es informativo: el comercio debe confirmar por API o webhook. */
    public Outcome done(SessionRow s) {
        var m = merchants.find(s.merchantId()).orElseThrow();
        return new Outcome(Next.DONE, null, registry.of(m.profile()).redirectAfter(m, s, sessions.view(s)));
    }

    private String attempt(SessionRow s, CardVault.Token t, String ip, String ua, String result, String code, String auth, String rrn) {
        String id = Crypto.id("att_");
        db.sql("INSERT INTO payment_attempts(id,session_id,token,bin,last4,brand,fingerprint,src_ip,user_agent,result,response_code) VALUES(?,?,?,?,?,?,?,?,?,?,?)")
          .params(id, s.id(), t == null ? null : t.token(), t == null ? null : t.bin(), t == null ? null : t.last4(),
                  t == null ? null : t.brand(), t == null ? null : t.fingerprint(), ip, ua == null ? null : ua.substring(0, Math.min(ua.length(), 200)), result, code).update();
        return id;
    }
    private static String stan(String attemptId) { return String.format("%06d", Math.abs(attemptId.hashCode()) % 1_000_000); }
}
