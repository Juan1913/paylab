package com.paylab.core.fraud;

import com.paylab.core.config.Props;
import com.paylab.core.obs.Events;
import java.util.Optional;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

/** Reglas de velocidad previas a la autorizacion. Todas registran la decision y el evento fraud_rule_hit. */
@Service
public class FraudService {
    private final JdbcClient db; private final Props p;
    public FraudService(JdbcClient db, Props p) { this.db = db; this.p = p; }

    /** @return regla disparada, o vacio si puede continuar. */
    public Optional<String> evaluate(String sessionId, String ip, String fingerprint) {
        int ipAttempts = count("SELECT count(*) FROM payment_attempts WHERE src_ip=? AND created_at > now() - interval '5 minutes'", ip);
        if (ipAttempts >= p.ipAttempts5m()) return hit(sessionId, ip, "ip_velocity");
        int distinct = count("SELECT count(DISTINCT fingerprint) FROM payment_attempts WHERE src_ip=? AND created_at > now() - interval '10 minutes'", ip);
        if (distinct >= p.ipDistinctCards10m()) return hit(sessionId, ip, "card_testing_ip");
        if (fingerprint != null) {
            // Solo rechazos reales del emisor: contar tambien los 'blocked' haria que un bloqueo (p. ej. por ip_velocity)
            // sume contra la tarjeta y que cada nuevo bloqueo extienda el castigo (regla que se retroalimenta).
            int declines = count("SELECT count(*) FROM payment_attempts WHERE fingerprint=? AND result = 'declined' AND created_at > now() - interval '10 minutes'", fingerprint);
            if (declines >= p.cardDeclines10m()) return hit(sessionId, ip, "card_decline_velocity");
        }
        return Optional.empty();
    }
    private int count(String sql, String arg) { return db.sql(sql).param(arg).query(Integer.class).single(); }
    private Optional<String> hit(String sessionId, String ip, String rule) {
        db.sql("INSERT INTO fraud_decisions(session_id,src_ip,rule,action) VALUES(?,?,?,'block')").params(sessionId, ip, rule).update();
        Events.log("fraud_rule_hit", "rule", rule, "action", "block", "session_id", sessionId);
        return Optional.of(rule);
    }
}
