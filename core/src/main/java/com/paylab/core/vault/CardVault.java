package com.paylab.core.vault;

import com.paylab.core.util.Crypto;
import com.paylab.core.util.Luhn;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

@Service
public class CardVault {
    public record Token(String token, String bin, String last4, String brand, String fingerprint) {}
    public record Card(String pan, int expMonth, int expYear) {}
    private final JdbcClient db; private final Vault vault;
    public CardVault(JdbcClient db, Vault vault) { this.db = db; this.vault = vault; }

    public Token tokenize(String pan, int expMonth, int expYear) {
        String t = Crypto.id("tok_"), fp = vault.fingerprint(pan), brand = Luhn.brand(pan);
        String bin = pan.substring(0, 6), last4 = pan.substring(pan.length() - 4);
        db.sql("INSERT INTO card_tokens(token,pan_enc,exp_enc,fingerprint,bin,last4,brand) VALUES(?,?,?,?,?,?,?)")
          .params(t, vault.encrypt(pan), vault.encrypt(expMonth + "/" + expYear), fp, bin, last4, brand).update();
        return new Token(t, bin, last4, brand, fp);
    }
    public Card detokenize(String token) {
        var row = db.sql("SELECT pan_enc, exp_enc FROM card_tokens WHERE token=?").param(token)
                .query((rs, i) -> new String[]{rs.getString(1), rs.getString(2)}).single();
        String[] e = vault.decrypt(row[1]).split("/");
        return new Card(vault.decrypt(row[0]), Integer.parseInt(e[0]), Integer.parseInt(e[1]));
    }
}
