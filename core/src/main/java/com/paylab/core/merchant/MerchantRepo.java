package com.paylab.core.merchant;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.paylab.core.vault.Vault;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
public class MerchantRepo {
    private final JdbcClient db; private final Vault vault; private final ObjectMapper om;
    public MerchantRepo(JdbcClient db, Vault vault, ObjectMapper om) { this.db = db; this.vault = vault; this.om = om; }

    public Optional<Merchant> findByKeyId(String keyId) {
        return db.sql("SELECT * FROM merchants WHERE profile='generic' AND key_id=?").param(keyId).query(Merchant.class).optional();
    }
    public Optional<Merchant> find(String id) {
        return db.sql("SELECT * FROM merchants WHERE id=?").param(id).query(Merchant.class).optional();
    }
    /** Busqueda por la identidad del proveedor (login, llave publica...). Usar para autenticar en un perfil. */
    public Optional<Merchant> findByLookup(String profile, String lookupKey) {
        return db.sql("SELECT * FROM merchants WHERE profile=? AND lookup_key=?").params(profile, lookupKey).query(Merchant.class).optional();
    }
    /** Credenciales del perfil descifradas; incluye webhook_secret. */
    public Map<String, String> config(Merchant m) {
        try {
            Map<String, String> cfg = new HashMap<>();
            if (m.profileConfig() != null) cfg.putAll(om.readValue(vault.decrypt(m.profileConfig()), new TypeReference<Map<String, String>>() {}));
            String ws = vault.decrypt(m.webhookSecretEnc());
            if (!ws.isEmpty()) cfg.put("webhook_secret", ws);
            return cfg;
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) { throw new IllegalStateException(e); }
    }
}
