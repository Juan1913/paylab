package com.paylab.core.provider.payu;

import com.paylab.core.merchant.Merchant;
import com.paylab.core.provider.MerchantProvisioner;
import com.paylab.core.provider.Notification;
import com.paylab.core.provider.NotificationEvent;
import com.paylab.core.provider.ProviderAdapter;
import com.paylab.core.provider.Redirect;
import com.paylab.core.session.SessionRow;
import java.math.BigDecimal;
import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.springframework.stereotype.Component;

/**
 * Perfil PayU Latam (Colombia). Emula: WebCheckout (formulario, pagina de respuesta, confirmacion), Reports API 4.0 y Payments API 4.0.
 * Version emulada: documentacion de developers.payulatam.com/latam/{en,es}/docs (paginas modificadas 2025-05 a 2026-05, leidas 2026-12-14).
 * Notificacion = "confirmation page": POST application/x-www-form-urlencoded con {@code sign} (sin cabecera de firma).
 */
@Component
public class PayuAdapter implements ProviderAdapter {
    private static final DateTimeFormatter TS = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss").withZone(ZoneOffset.UTC);
    private final PayuState state; private final PayuMerchants merchants;
    public PayuAdapter(PayuState state, PayuMerchants merchants) { this.state = state; this.merchants = merchants; }

    @Override public String profile() { return PayuState.PROFILE; }

    /**
     * Reintentos: la doc (confirmation-url / confirmation-page, EN y ES) NO documenta politica de reintentos HTTP; solo existe el campo
     * {@code attempts} ("numero de intentos que PayU realizo para enviar la confirmacion"). DECISION DE LABORATORIO (no es PayU):
     * 1 intento + 5 reintentos a +1 min, +5 min, +30 min, +2 h, +12 h; el campo attempts lleva el numero de intento.
     */
    @Override public long[] retryBackoffSeconds() { return DEFAULT_BACKOFF_SECONDS; }

    /**
     * Entregado = HTTP 200 exactamente. La doc pide que el comercio "devuelva un estado estandar HTTP 200 OK". DECISION DE LABORATORIO:
     * cualquier otro codigo (incluidos 201/204/409) cuenta como fallo y se reintenta, asi el comercio no pierde confirmaciones por un 2xx ambiguo.
     */
    @Override public boolean delivered(int httpStatus) { return httpStatus == 200; }

    @Override
    public void provision(MerchantProvisioner p) {
        for (int n = 1; n <= 9; n++) {
            String mid = System.getenv("PAYU_" + n + "_MERCHANT_ID");
            if (mid == null || mid.isBlank()) continue;
            String acc = env(n, "ACCOUNT_ID"), login = env(n, "API_LOGIN"), key = env(n, "API_KEY"), url = env(n, "WEBHOOK_URL"), hm = System.getenv("PAYU_" + n + "_HMAC_SECRET");
            if (!mid.matches("\\d{1,12}")) throw new IllegalStateException("PAYU_" + n + "_MERCHANT_ID invalido");
            if (!acc.matches("\\d{1,6}")) throw new IllegalStateException("PAYU_" + n + "_ACCOUNT_ID invalido");
            if (!login.matches("[A-Za-z0-9_]{12,32}")) throw new IllegalStateException("PAYU_" + n + "_API_LOGIN invalido (12-32, [A-Za-z0-9_])");
            if (!key.matches("[A-Za-z0-9_]{6,32}")) throw new IllegalStateException("PAYU_" + n + "_API_KEY invalida (6-32, [A-Za-z0-9_], sin '~')");
            if (hm != null && !hm.isBlank() && hm.length() < 16) throw new IllegalStateException("PAYU_" + n + "_HMAC_SECRET demasiado corto");
            Set<String> hosts = new LinkedHashSet<>(Arrays.asList(System.getenv().getOrDefault("PAYU_" + n + "_RETURN_HOSTS", "localhost,merchantsim,payu-recv").split(",")));
            try { String h = URI.create(System.getenv().getOrDefault("PUBLIC_BASE_URL", "https://localhost:8443")).getHost(); if (h != null) hosts.add(h); }
            catch (IllegalArgumentException ignored) { }
            Map<String, String> cfg = new LinkedHashMap<>();
            cfg.put("merchant_id", mid); cfg.put("account_id", acc); cfg.put("api_login", login); cfg.put("api_key", key);
            if (hm != null && !hm.isBlank()) cfg.put("hmac_secret", hm);
            p.upsert(new MerchantProvisioner.Spec(PayuMerchants.idOf(mid), System.getenv().getOrDefault("PAYU_" + n + "_NAME", "Comercio PayU " + n),
                    PayuState.PROFILE, null, null, login, cfg, url, String.join(",", hosts)));
        }
    }
    private static String env(int n, String k) {
        String v = System.getenv("PAYU_" + n + "_" + k);
        if (v == null || v.isBlank()) throw new IllegalStateException("falta PAYU_" + n + "_" + k);
        return v;
    }

    // ---------------------------------------------------------------- confirmacion (server to server)
    @Override
    @SuppressWarnings("unchecked")
    public Notification buildNotification(Merchant m, Map<String, String> cfg, NotificationEvent ev, int attempt) {
        // PayU solo notifica estados finales: aprobada (4), rechazada (6), expirada (5). Cancelacion del pagador = rechazada (decision de lab).
        if (!Set.of("APPROVED", "DECLINED", "EXPIRED", "CANCELLED").contains(ev.status())) return null;
        var order = state.orderOfSession(ev.sessionId()).orElse(null);
        if (order == null) return null;
        var att = state.lastAttempt(ev.sessionId());
        var st = state.map(ev.status(), att, order.get("gw"));
        String apiKey = cfg.get("api_key"), mid = cfg.get("merchant_id");
        BigDecimal value = PayuState.units(ev.amount());
        PayuSign.Algo algo = PayuSign.Algo.parse(order.get("algo"));
        String sign = PayuSign.digest(algo, PayuSign.confirmationMessage(apiKey, mid, ev.reference(), value, ev.currency(), st.polState()),
                cfg.getOrDefault("hmac_secret", apiKey));
        Map<String, Object> pay = ev.session().get("payment") instanceof Map<?, ?> mm ? (Map<String, Object>) mm : Map.of();
        String ts = TS.format(Instant.ofEpochSecond(ev.created()));
        Map<String, String> f = new LinkedHashMap<>();
        f.put("merchant_id", mid); f.put("state_pol", String.valueOf(st.polState())); f.put("risk", "0.00");
        f.put("response_code_pol", String.valueOf(st.polCode())); f.put("reference_sale", ev.reference()); f.put("reference_pol", order.get("orderId"));
        f.put("sign", sign);
        f.put("extra1", nz(order.get("extra1"))); f.put("extra2", nz(order.get("extra2"))); f.put("extra3", nz(order.get("extra3")));
        f.put("payment_method_type", "2"); f.put("payment_method_name", String.valueOf(pay.getOrDefault("brand", "")).toUpperCase());
        f.put("installments_number", order.getOrDefault("installments", "1"));
        f.put("value", PayuState.plain(value)); f.put("tax", order.getOrDefault("tax", "0.00")); f.put("additional_value", "0.00");
        f.put("transaction_date", ts); f.put("date", ts); f.put("currency", ev.currency());
        f.put("email_buyer", nz(order.get("buyerEmail"))); f.put("cus", ""); f.put("pse_bank", "");
        f.put("test", order.getOrDefault("test", "1")); f.put("description", nz(order.get("description")));
        f.put("transaction_id", order.get("tx")); f.put("authorization_code", nz((String) pay.get("auth_code")));
        f.put("response_message_pol", st.responseName()); f.put("attempts", String.valueOf(attempt)); f.put("exchange_rate", "1.00");
        f.put("commision_pol", "0.00"); f.put("commision_pol_currency", ev.currency());
        att.ifPresent(a -> { if (a.last4() != null) f.put("cc_number", "************" + a.last4()); });
        StringBuilder body = new StringBuilder();
        f.forEach((k, v) -> { if (body.length() > 0) body.append('&'); body.append(enc(k)).append('=').append(enc(v)); });
        // Destino: SIEMPRE el registrado del comercio (la doc permite confirmationUrl por peticion; el lab solo valida su host y la ignora).
        return new Notification(m.webhookUrl(), body.toString(), Map.of("Content-Type", "application/x-www-form-urlencoded"));
    }

    // ---------------------------------------------------------------- pagina de respuesta (GET)
    /** Retorno al comercio: GET a responseUrl con los parametros de la pagina de respuesta. Informativo; la verdad es la confirmacion/Reports. */
    @Override
    @SuppressWarnings("unchecked")
    public Redirect redirectAfter(Merchant m, SessionRow s, Map<String, Object> view) {
        var order = state.orderOfSession(s.id()).orElse(Map.of());
        var cred = merchants.cred(m);
        var att = state.lastAttempt(s.id());
        var st = state.map(s.status(), att, order.get("gw"));
        BigDecimal tx = PayuState.units(s.amount());
        PayuSign.Algo algo = PayuSign.Algo.parse(order.get("algo"));
        String sig = PayuSign.digest(algo, PayuSign.responseMessage(cred.apiKey(), cred.merchantId(), s.reference(), tx, s.currency(), st.lapState()), cred.hmacKey());
        Map<String, Object> pay = view.get("payment") instanceof Map<?, ?> mm ? (Map<String, Object>) mm : Map.of();
        Map<String, String> p = new LinkedHashMap<>();
        p.put("merchantId", cred.merchantId()); p.put("merchant_name", m.name()); p.put("merchant_address", "");
        p.put("telephone", ""); p.put("merchant_url", ""); p.put("transactionState", String.valueOf(st.lapState()));
        p.put("lapTransactionState", st.lapName()); p.put("message", st.lapName()); p.put("risk", "0.00");
        p.put("polResponseCode", String.valueOf(st.polCode())); p.put("lapResponseCode", st.responseName());
        p.put("polTransactionState", String.valueOf(st.polState()));
        p.put("referenceCode", s.reference()); p.put("reference_pol", nz(order.get("orderId"))); p.put("transactionId", nz(order.get("tx")));
        p.put("description", nz(order.get("description"))); p.put("trazabilityCode", nz((String) pay.get("auth_code")));
        p.put("cus", ""); p.put("extra1", nz(order.get("extra1"))); p.put("extra2", nz(order.get("extra2"))); p.put("extra3", nz(order.get("extra3")));
        p.put("authorizationCode", nz((String) pay.get("auth_code"))); p.put("lapPaymentMethod", String.valueOf(pay.getOrDefault("brand", "")).toUpperCase());
        p.put("lapPaymentMethodType", "CREDIT_CARD"); p.put("polPaymentMethodType", "2");
        p.put("installmentsNumber", order.getOrDefault("installments", "1"));
        p.put("TX_VALUE", PayuState.plain(tx)); p.put("TX_TAX", order.getOrDefault("tax", "0.00")); p.put("currency", s.currency());
        p.put("buyerEmail", nz(order.get("buyerEmail"))); p.put("processingDate", TS.format(Instant.now()).substring(0, 10));
        p.put("signature", sig);
        return Redirect.get(s.returnUrl(), p);
    }

    private static String nz(String s) { return s == null ? "" : s; }
    private static String enc(String s) { return URLEncoder.encode(s, StandardCharsets.UTF_8); }
}
