package com.paylab.core.ledger;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

/** Partida doble por aprobacion: fondos en transito (debe) contra cuenta por pagar al comercio (haber). */
@Service
public class LedgerService {
    private final JdbcClient db;
    public LedgerService(JdbcClient db) { this.db = db; }
    public void recordApproval(String sessionId, String merchantId, long amount, String currency) {
        db.sql("INSERT INTO ledger_entries(session_id,account,debit,credit,currency) VALUES(?,?,?,0,?)")
          .params(sessionId, "customer_funds_clearing", amount, currency).update();
        db.sql("INSERT INTO ledger_entries(session_id,account,debit,credit,currency) VALUES(?,?,0,?,?)")
          .params(sessionId, "merchant_payable:" + merchantId, amount, currency).update();
    }
}
