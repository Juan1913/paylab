package com.paylab.core.provider.payu;

import com.paylab.core.provider.ProviderRefs;
import com.paylab.core.session.SessionRow;
import java.math.BigDecimal;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * Estado propio de PayU sobre {@link ProviderRefs}: una sesion canonica = una orden PayU (orderId numerico) = una transaccion (UUID).
 *  - kind "order":   ref = orderId           -> sesion, data = campos de la orden
 *  - kind "txn":     ref = transactionId     -> sesion
 *  - kind "refcode": ref = merchantId|referenceCode -> primera sesion, data.orders = "id1,id2,..."
 * No depende de SessionService (el adaptador lo usa y SessionService -> WebhookService -> registro de perfiles: evita ciclos).
 */
@Component
public class PayuState {
    public static final String PROFILE = "payu";
    private static final SecureRandom RNG = new SecureRandom();
    private final ProviderRefs refs; private final JdbcClient db;
    public PayuState(ProviderRefs refs, JdbcClient db) { this.refs = refs; this.db = db; }

    /** Estados PayU de una sesion (tabla de la ficha, seccion 7). */
    public record St(int lapState, String lapName, int polState, String responseName, int polCode, String txState) {}
    public record Attempt(String result, String responseCode, String authCode, String bin, String last4, String brand) {}

    public ProviderRefs refs() { return refs; }

    /** Id de orden numerico de 9 digitos, no secuencial, sin colisiones (se comprueba contra todos los comercios). */
    public String newOrderId() {
        for (int i = 0; i < 20; i++) {
            String id = String.valueOf(100_000_000L + (long) (RNG.nextDouble() * 899_999_999L));
            if (refs.findAny(PROFILE, "order", id).isEmpty()) return id;
        }
        throw new IllegalStateException("sin id de orden");
    }
    public static String newTransactionId() { return UUID.randomUUID().toString(); }

    public synchronized void createOrder(String merchantId, SessionRow s, Map<String, String> data) {
        String orderId = data.get("orderId");
        refs.put(PROFILE, "order", orderId, s.id(), merchantId, data);
        refs.put(PROFILE, "txn", data.get("tx"), s.id(), merchantId, Map.of("orderId", orderId));
        String key = merchantId + "|" + data.get("referenceCode");
        var prev = refs.find(PROFILE, "refcode", key, merchantId);
        String list = prev.map(r -> r.data().getOrDefault("orders", "") + "," + orderId).orElse(orderId);
        refs.put(PROFILE, "refcode", key, prev.map(r -> r.sessionId()).orElse(s.id()), merchantId, Map.of("orders", list));
    }

    public synchronized void update(String merchantId, SessionRow s, Map<String, String> data) {
        refs.put(PROFILE, "order", data.get("orderId"), s.id(), merchantId, data);
    }

    /** Ordenes (mas reciente primero) de una referencia, solo del comercio. */
    public List<String> ordersOfReference(String merchantId, String referenceCode) {
        var r = refs.find(PROFILE, "refcode", merchantId + "|" + referenceCode, merchantId);
        List<String> out = new ArrayList<>();
        if (r.isPresent()) for (String id : r.get().data().getOrDefault("orders", "").split(",")) if (!id.isBlank()) out.add(0, id);
        return out;
    }

    public Optional<Map<String, String>> orderOfSession(String sessionId) {
        return refs.forSession(PROFILE, "order", sessionId).map(r -> new HashMap<>(r.data()));
    }

    /** Ultimo intento de pago registrado por el nucleo (solo lectura). Nunca contiene PAN completo. */
    public Optional<Attempt> lastAttempt(String sessionId) {
        return db.sql("SELECT result,response_code,auth_code,bin,last4,brand FROM payment_attempts WHERE session_id=? ORDER BY created_at DESC LIMIT 1")
                .param(sessionId).query((rs, i) -> new Attempt(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4), rs.getString(5), rs.getString(6))).optional();
    }

    /** Estado canonico + datos -> estados PayU. {@code gw} = codigo de rechazo decidido por la pasarela (no por el adquirente). */
    public St map(String status, Optional<Attempt> att, String gw) {
        switch (status) {
            case "APPROVED": return new St(4, "APPROVED", 4, "APPROVED", 1, "APPROVED");
            case "EXPIRED":  return new St(5, "EXPIRED", 5, "EXPIRED_TRANSACTION", 20, "EXPIRED");
            case "CANCELLED": return new St(6, "DECLINED", 6, "ABANDONED_TRANSACTION", 19, "DECLINED");
            case "ERROR":    return new St(104, "ERROR", 6, "ERROR", 9999, "ERROR");
            case "DECLINED": {
                String name = gw != null && !gw.isEmpty() ? gw : switch (att.map(Attempt::responseCode).orElse("")) {
                    case "05" -> "ENTITY_DECLINED"; case "51" -> "INSUFFICIENT_FUNDS"; case "54" -> "EXPIRED_CARD";
                    case "14" -> "INVALID_CARD"; case "FR" -> "ANTIFRAUD_REJECTED"; default -> "PAYMENT_NETWORK_REJECTED"; };
                return new St(6, "DECLINED", 6, name, polCode(name), "DECLINED");
            }
            default: return new St(7, "PENDING", 7, "PENDING_TRANSACTION_CONFIRMATION", 25, "PENDING");
        }
    }

    /** Codigos pol de la ficha (seccion 7). */
    static int polCode(String name) {
        return switch (name) {
            case "APPROVED" -> 1; case "PAYMENT_NETWORK_REJECTED" -> 4; case "ENTITY_DECLINED" -> 5; case "INSUFFICIENT_FUNDS" -> 6;
            case "INVALID_CARD" -> 7; case "EXPIRED_CARD" -> 9; case "INVALID_EXPIRATION_DATE_OR_SECURITY_CODE" -> 12;
            case "CREDIT_CARD_NOT_AUTHORIZED_FOR_INTERNET_TRANSACTIONS" -> 22; case "ANTIFRAUD_REJECTED" -> 23;
            default -> 9999; };
    }

    /** Valor en unidades (COP etc.) con 2 decimales a partir de unidades menores. */
    public static BigDecimal units(long minor) { return BigDecimal.valueOf(minor, 2); }
    public static String plain(BigDecimal v) { return v.setScale(2, java.math.RoundingMode.HALF_EVEN).toPlainString(); }

    public static Map<String, String> mutable(Map<String, String> m) { return new LinkedHashMap<>(m); }
}
