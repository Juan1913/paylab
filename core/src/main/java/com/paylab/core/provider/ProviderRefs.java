package com.paylab.core.provider;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.Map;
import java.util.Optional;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * Identificadores externos de un perfil (p. ej. payment_id numerico de Mercado Pago, cs_/pi_ de Stripe, token de Transbank)
 * asociados a una sesion canonica. Usar siempre {@code merchantId} al consultar para impedir el acceso a objetos ajenos (IDOR).
 */
@Component
public class ProviderRefs {
    public record Ref(String profile, String kind, String ref, String sessionId, String merchantId, Map<String, String> data) {}
    private final JdbcClient db; private final ObjectMapper om;
    public ProviderRefs(JdbcClient db, ObjectMapper om) { this.db = db; this.om = om; }

    public void put(String profile, String kind, String ref, String sessionId, String merchantId, Map<String, String> data) {
        try {
            db.sql("INSERT INTO provider_refs(profile,kind,ref,session_id,merchant_id,data) VALUES(?,?,?,?,?,?) ON CONFLICT (profile,kind,ref) DO UPDATE SET data=EXCLUDED.data")
              .params(profile, kind, ref, sessionId, merchantId, om.writeValueAsString(data == null ? Map.of() : data)).update();
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) { throw new IllegalStateException(e); }
    }
    /** Busca por referencia externa, SOLO dentro del comercio indicado. */
    public Optional<Ref> find(String profile, String kind, String ref, String merchantId) {
        return db.sql("SELECT profile,kind,ref,session_id,merchant_id,data FROM provider_refs WHERE profile=? AND kind=? AND ref=? AND merchant_id=?")
                .params(profile, kind, ref, merchantId).query((rs, i) -> map(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4), rs.getString(5), rs.getString(6))).optional();
    }
    /** Busca por referencia externa sin filtrar comercio (solo para flujos del cliente final con token, p. ej. retorno del checkout). */
    public Optional<Ref> findAny(String profile, String kind, String ref) {
        return db.sql("SELECT profile,kind,ref,session_id,merchant_id,data FROM provider_refs WHERE profile=? AND kind=? AND ref=?")
                .params(profile, kind, ref).query((rs, i) -> map(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4), rs.getString(5), rs.getString(6))).optional();
    }
    /** Primera referencia de un tipo para una sesion. */
    public Optional<Ref> forSession(String profile, String kind, String sessionId) {
        return db.sql("SELECT profile,kind,ref,session_id,merchant_id,data FROM provider_refs WHERE profile=? AND kind=? AND session_id=? ORDER BY created_at LIMIT 1")
                .params(profile, kind, sessionId).query((rs, i) -> map(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4), rs.getString(5), rs.getString(6))).optional();
    }
    private Ref map(String p, String k, String r, String s, String m, String d) {
        try { return new Ref(p, k, r, s, m, d == null ? Map.of() : om.readValue(d, new TypeReference<Map<String, String>>() {})); }
        catch (com.fasterxml.jackson.core.JsonProcessingException e) { throw new IllegalStateException(e); }
    }
}
