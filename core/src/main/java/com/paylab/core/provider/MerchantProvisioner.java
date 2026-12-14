package com.paylab.core.provider;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.paylab.core.obs.Events;
import com.paylab.core.vault.Vault;
import java.util.Map;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/** Alta/actualizacion idempotente de comercios de laboratorio. Las credenciales del perfil se guardan cifradas. */
@Component
public class MerchantProvisioner {
    public record Spec(String id, String name, String profile, String keyId, String keyHash, String lookupKey,
                       Map<String, String> config, String webhookUrl, String returnHosts) {}
    private final JdbcClient db; private final Vault vault; private final ObjectMapper om;
    public MerchantProvisioner(JdbcClient db, Vault vault, ObjectMapper om) { this.db = db; this.vault = vault; this.om = om; }

    public void upsert(Spec s) {
        try {
            String cfg = vault.encrypt(om.writeValueAsString(s.config() == null ? Map.of() : s.config()));
            String whsec = vault.encrypt(s.config() == null ? "" : s.config().getOrDefault("webhook_secret", ""));
            db.sql("""
                INSERT INTO merchants(id,name,profile,key_id,key_hash,lookup_key,profile_config,webhook_url,webhook_secret_enc,return_hosts)
                VALUES(?,?,?,?,?,?,?,?,?,?)
                ON CONFLICT (id) DO UPDATE SET name=EXCLUDED.name, profile=EXCLUDED.profile, key_id=EXCLUDED.key_id,
                  key_hash=EXCLUDED.key_hash, lookup_key=EXCLUDED.lookup_key, profile_config=EXCLUDED.profile_config,
                  webhook_url=EXCLUDED.webhook_url, webhook_secret_enc=EXCLUDED.webhook_secret_enc, return_hosts=EXCLUDED.return_hosts""")
              .params(s.id(), s.name(), s.profile(), s.keyId(), s.keyHash(), s.lookupKey(), cfg, s.webhookUrl(), whsec, s.returnHosts()).update();
            Events.log("merchant_provisioned", "merchant_id", s.id(), "profile", s.profile());
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) { throw new IllegalStateException(e); }
    }
}
