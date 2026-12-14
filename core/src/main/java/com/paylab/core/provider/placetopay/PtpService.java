package com.paylab.core.provider.placetopay;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.paylab.core.merchant.Merchant;
import com.paylab.core.obs.Events;
import com.paylab.core.provider.ProviderRefs;
import com.paylab.core.security.ApiException;
import com.paylab.core.session.SessionRow;
import com.paylab.core.session.SessionService;
import com.paylab.core.util.Crypto;
import java.math.BigDecimal;
import java.net.URI;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Casos de uso de WebCheckout sobre el nucleo: createRequest, getRequestInformation y cancel.
 *
 * <p>requestId: la doc/OpenAPI lo define como entero (integer) asignado por Placetopay. Un entero secuencial seria enumerable
 * (IDOR/inferencia de volumen); en el lab es un entero aleatorio criptografico de 40-53 bits mapeado a la sesion con
 * {@link ProviderRefs}, y toda consulta exige el comercio dueno (otro comercio = inexistente).
 */
@Service
public class PtpService {
    static final String KIND = "request";
    static final Pattern REF = Pattern.compile("[\\p{L}\\p{N} _:/#$.,@+\\-]{1,32}");
    static final Pattern IP = Pattern.compile("[0-9A-Fa-f:.]{3,46}");
    static final Pattern LOCALE = Pattern.compile("[A-Za-z0-9]{2}_[A-Z]{2}");
    static final Pattern RID = Pattern.compile("[0-9]{1,16}");
    static final int DEFAULT_EXPIRATION_MIN = 30, MIN_EXPIRATION_MIN = 5, MAX_EXPIRATION_DAYS = 30;

    private final SessionService sessions; private final ProviderRefs refs; private final JdbcClient db; private final ObjectMapper om;
    public PtpService(SessionService s, ProviderRefs r, JdbcClient db, ObjectMapper om) { sessions = s; refs = r; this.db = db; this.om = om; }

    // ---------------------------------------------------------------- createRequest
    @Transactional
    public Map<String, Object> create(Merchant m, JsonNode b) {
        // Modalidades que el nucleo no soporta: se rechazan en lugar de ignorarlas en silencio.
        for (String f : new String[]{"subscription", "autopay"})
            if (b.hasNonNull(f)) throw PtpException.bad(f + " is not supported by this lab");
        if (b.hasNonNull("type")) throw PtpException.bad("type (checkin/autopay) is not supported by this lab");
        String ip = str(b, "ipAddress", 46, true);
        if (!IP.matcher(ip).matches()) throw PtpException.bad("ipAddress is not a valid IP address");
        String ua = str(b, "userAgent", 255, true);
        if (hasControl(ua)) throw PtpException.bad("userAgent contains invalid characters");
        String returnUrl = str(b, "returnUrl", 255, true);
        String cancelUrl = b.hasNonNull("cancelUrl") ? str(b, "cancelUrl", 255, true) : null;
        String locale = b.hasNonNull("locale") ? str(b, "locale", 5, true) : null;
        if (locale != null && !LOCALE.matcher(locale).matches()) throw PtpException.bad("locale must match ^\\w{2}_[A-Z]{2}$");
        checkNotificationUrl(m, b);

        JsonNode pay = b.get("payment");
        if (pay == null || !pay.isObject()) throw PtpException.bad("payment is required");
        if (pay.path("allowPartial").asBoolean(false)) throw PtpException.bad("payment.allowPartial is not supported by this lab");
        if (pay.hasNonNull("recurring") || pay.path("subscribe").asBoolean(false) || pay.hasNonNull("dispersion"))
            throw PtpException.bad("recurring, subscribe and dispersion are not supported by this lab");
        String reference = str(pay, "reference", 32, true);
        if (!REF.matcher(reference).matches()) throw PtpException.bad("Invalid reference: must be a string between 1 and 32 characters");
        String description = pay.hasNonNull("description") ? str(pay, "description", 255, true) : null;
        if (description != null && hasControl(description)) throw PtpException.bad("payment.description contains invalid characters");
        JsonNode amt = pay.get("amount");
        if (amt == null || !amt.isObject()) throw PtpException.bad("payment.amount is required");
        String currency = str(amt, "currency", 3, true);
        JsonNode totalNode = amt.get("total");
        if (totalNode == null || !totalNode.isNumber()) throw PtpException.bad("payment.amount.total must be a number");
        BigDecimal total = totalNode.decimalValue();
        if (total.signum() <= 0) throw PtpException.bad("The amount base its required to the payment");
        long minor;
        try { minor = total.movePointRight(2).longValueExact(); }
        catch (ArithmeticException e) { throw PtpException.bad("payment.amount.total supports at most 2 decimals"); }

        OffsetDateTime now = OffsetDateTime.now(), exp = now.plusMinutes(DEFAULT_EXPIRATION_MIN);
        if (b.hasNonNull("expiration")) {
            try { exp = OffsetDateTime.parse(str(b, "expiration", 35, true)); }
            catch (DateTimeParseException e) { throw PtpException.bad("expiration must be an ISO 8601 date-time"); }
            // Doc: minimo 5 min tras la creacion. Maximo 30 dias: DECISION DE LABORATORIO (la doc no define maximo).
            if (exp.isBefore(now.plusMinutes(MIN_EXPIRATION_MIN))) throw PtpException.bad("expiration must be at least 5 minutes after creation");
            if (exp.isAfter(now.plusDays(MAX_EXPIRATION_DAYS))) throw PtpException.bad("expiration must be within 30 days");
        }
        // DECISION DE LABORATORIO: la doc dice "unique payment reference" pero no el comportamiento ante duplicados.
        // Se bloquea reusar una referencia ya aprobada o con un pago en curso (evita doble cobro); las abiertas sin intento se permiten.
        int dup = db.sql("SELECT count(*) FROM payment_sessions WHERE merchant_id=? AND reference=? AND status IN ('APPROVED','PENDING_AUTH','THREEDS_REQUIRED')")
                .params(m.id(), reference).query(Integer.class).single();
        if (dup > 0) throw PtpException.bad("Invalid reference: already used by an approved or in-progress payment");

        SessionService.Result r;
        try {
            // PlacetoPay no tiene Idempotency-Key: cada createRequest es una sesion nueva (clave interna aleatoria).
            r = sessions.create(m, Crypto.id("ptp_"), new SessionService.CreateReq(reference, minor, currency, returnUrl, cancelUrl));
        } catch (ApiException e) { throw map(e); }
        String sid = (String) r.body().get("id");
        db.sql("UPDATE payment_sessions SET expires_at=? WHERE id=? AND merchant_id=?").params(exp, sid, m.id()).update();

        long rid = newId(); long internal = PtpSigner.randomId();
        Map<String, String> data = new HashMap<>();
        data.put("internalReference", String.valueOf(internal)); data.put("ip", ip); data.put("ua", ua);
        data.put("expiration", PtpStatus.fmt(exp));
        if (locale != null) data.put("locale", locale);
        if (description != null) data.put("description", description);
        refs.put(PtpAuth.PROFILE, KIND, String.valueOf(rid), sid, m.id(), data);
        Events.log("placetopay_session_created", "merchant_id", m.id(), "session_id", sid, "request_id", rid, "amount", minor, "currency", currency);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("status", PtpStatus.ok("PC", "The request has been processed successfully").toMap());
        out.put("requestId", rid);
        out.put("processUrl", r.body().get("checkout_url"));
        return out;
    }

    private long newId() {
        for (int i = 0; i < 8; i++) {
            long id = PtpSigner.randomId();
            if (refs.findAny(PtpAuth.PROFILE, KIND, String.valueOf(id)).isEmpty()) return id;
        }
        throw new IllegalStateException("no se pudo generar requestId");
    }

    /**
     * notificationUrl no existe en createRequest segun el OpenAPI oficial (solo dentro de recurring); el sitio la configura aparte.
     * DECISION DE LABORATORIO: si llega, su host debe ser el del webhook registrado; igual se usa SIEMPRE la URL registrada.
     */
    private void checkNotificationUrl(Merchant m, JsonNode b) {
        if (!b.hasNonNull("notificationUrl")) return;
        try {
            String u = b.get("notificationUrl").asText();
            URI uri = URI.create(u);
            URI reg = URI.create(m.webhookUrl());
            if (!b.get("notificationUrl").isTextual() || u.length() > 255 || uri.getHost() == null || uri.getUserInfo() != null
                    || !uri.getHost().equalsIgnoreCase(reg.getHost())) throw new IllegalArgumentException();
        } catch (IllegalArgumentException e) { throw PtpException.bad("notificationUrl: host is not registered for this site"); }
    }

    private static PtpException map(ApiException e) {
        return PtpException.bad(switch (e.code) {
            case "invalid_return_url" -> "returnUrl/cancelUrl: URL host is not registered for this site";
            case "invalid_currency" -> "payment.amount.currency is not supported";
            case "invalid_amount" -> "payment.amount.total is out of range";
            case "invalid_reference" -> "Invalid reference: must be a string between 1 and 32 characters";
            default -> "The request is not valid";
        });
    }

    // ---------------------------------------------------------------- getRequestInformation
    public Map<String, Object> query(Merchant m, String requestId) {
        var ref = owned(m, requestId);
        SessionRow s = sessions.find(ref.sessionId(), m.id()).orElseThrow(PtpException::notFound);
        return information(s, ref);
    }

    // ---------------------------------------------------------------- cancel
    @Transactional
    public Map<String, Object> cancel(Merchant m, String requestId) {
        var ref = owned(m, requestId);
        SessionRow s = sessions.find(ref.sessionId(), m.id()).orElseThrow(PtpException::notFound);
        // Solo sin pagos aprobados ni en procesamiento: el nucleo solo cancela CREATED/PENDING_AUTH.
        if (!s.open()) throw new PtpException(400, PtpStatus.failed("request_not_valid", "ACTION NOT ALLOWED"));
        // Se marca ANTES para que la notificacion (misma transaccion) indique MC (cancelada por el comercio).
        Map<String, String> data = new HashMap<>(ref.data()); data.put("cancelledBy", "merchant");
        refs.put(PtpAuth.PROFILE, KIND, requestId, s.id(), m.id(), data);
        try { sessions.cancel(s.id(), m); }
        catch (ApiException e) { throw new PtpException(400, PtpStatus.failed("request_not_valid", "ACTION NOT ALLOWED")); }
        SessionRow after = sessions.find(s.id(), m.id()).orElseThrow(PtpException::notFound);
        Events.log("placetopay_session_cancelled", "merchant_id", m.id(), "session_id", s.id(), "request_id", requestId);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("status", PtpStatus.ok("00", "The request has been processed successfully").toMap());
        out.put("session", information(after, new ProviderRefs.Ref(ref.profile(), ref.kind(), ref.ref(), ref.sessionId(), ref.merchantId(), data)));
        return out;
    }

    /** Sesion de ESTE comercio o 404 identico al de una inexistente (y evento con scope other_merchant). */
    private ProviderRefs.Ref owned(Merchant m, String requestId) {
        if (requestId != null && RID.matcher(requestId).matches()) {
            var own = refs.find(PtpAuth.PROFILE, KIND, requestId, m.id());
            if (own.isPresent()) return own.get();
            boolean other = refs.findAny(PtpAuth.PROFILE, KIND, requestId).isPresent();
            Events.log("session_not_found", "profile", PtpAuth.PROFILE, "merchant_id", m.id(), "scope", other ? "other_merchant" : "unknown");
        } else {
            Events.log("session_not_found", "profile", PtpAuth.PROFILE, "merchant_id", m.id(), "scope", "invalid_id");
        }
        throw PtpException.notFound();
    }

    Map<String, Object> information(SessionRow s, ProviderRefs.Ref ref) {
        Map<String, Object> sv = sessions.view(s);
        OffsetDateTime upd = db.sql("SELECT updated_at FROM payment_sessions WHERE id=?").param(s.id()).query(OffsetDateTime.class).single();
        String date = PtpStatus.fmt(upd);
        boolean byMerchant = "merchant".equals(ref.data().get("cancelledBy"));
        PtpStatus st = PtpStatus.forSession(s.status(), byMerchant, date);

        Map<String, Object> req = new LinkedHashMap<>();
        if (ref.data().get("locale") != null) req.put("locale", ref.data().get("locale"));
        Map<String, Object> payment = new LinkedHashMap<>();
        payment.put("reference", s.reference());
        if (ref.data().get("description") != null) payment.put("description", ref.data().get("description"));
        payment.put("amount", amount(s.currency(), s.amount()));
        payment.put("allowPartial", false); payment.put("subscribe", false);
        req.put("payment", payment);
        req.put("returnUrl", s.returnUrl());
        if (s.cancelUrl() != null) req.put("cancelUrl", s.cancelUrl());
        req.put("ipAddress", ref.data().get("ip")); req.put("userAgent", ref.data().get("ua"));
        req.put("expiration", PtpStatus.fmt(s.expiresAt()));

        List<Object> pays = null;
        @SuppressWarnings("unchecked") Map<String, Object> p = (Map<String, Object>) sv.get("payment");
        boolean showPay = p != null && !List.of("CREATED", "CANCELLED", "EXPIRED").contains(s.status());
        if (showPay) {
            long internal = Long.parseLong(ref.data().getOrDefault("internalReference", "0"));
            PtpStatus ps = switch (s.status()) {
                case "APPROVED" -> new PtpStatus("APPROVED", "00", "Approved", date);
                case "DECLINED", "ERROR" -> new PtpStatus("REJECTED", "XN", "Rejected", date);
                default -> new PtpStatus("PENDING", "PT", "Pending", date);
            };
            Map<String, Object> t = new LinkedHashMap<>();
            t.put("status", ps.toMap()); t.put("internalReference", internal);
            String brand = String.valueOf(p.get("brand"));
            t.put("paymentMethod", switch (brand) { case "visa" -> "visa"; case "mastercard" -> "master"; case "amex" -> "amex"; default -> "unknown"; });
            t.put("paymentMethodName", switch (brand) { case "visa" -> "Visa"; case "mastercard" -> "MasterCard"; case "amex" -> "American Express"; default -> "Unknown"; });
            Map<String, Object> am = new LinkedHashMap<>();
            am.put("from", amount(s.currency(), s.amount())); am.put("to", amount(s.currency(), s.amount())); am.put("factor", 1);
            t.put("amount", am);
            if (s.status().equals("APPROVED")) {
                t.put("authorization", p.get("auth_code"));
                t.put("receipt", String.format("%06d", Math.floorMod(Crypto.sha256Hex(String.valueOf(internal)).hashCode(), 1_000_000)));
            }
            t.put("reference", s.reference()); t.put("refunded", false);
            t.put("processorFields", List.of(Map.of("keyword", "lastDigits", "value", String.valueOf(p.get("last4")), "displayOn", "none")));
            pays = new ArrayList<>(); pays.add(t);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("requestId", Long.parseLong(ref.ref()));
        out.put("status", st.toMap());
        out.put("request", req);
        out.put("payment", pays);
        out.put("subscription", null);
        return out;
    }

    /** Unidades menores del nucleo -> total decimal de WebCheckout (entero si no hay centavos). */
    static Map<String, Object> amount(String currency, long minor) {
        Map<String, Object> a = new LinkedHashMap<>();
        a.put("currency", currency.trim());
        a.put("total", minor % 100 == 0 ? (Object) (minor / 100) : BigDecimal.valueOf(minor, 2));
        return a;
    }

    private static String str(JsonNode n, String f, int max, boolean required) {
        JsonNode v = n.get(f);
        if (v == null || v.isNull()) { if (required) throw PtpException.bad(f + " is required"); return null; }
        if (!v.isTextual()) throw PtpException.bad(f + " must be a string");
        String s = v.asText();
        if (s.isEmpty() || s.length() > max) throw PtpException.bad(f + " must be between 1 and " + max + " characters");
        return s;
    }
    private static boolean hasControl(String s) { return s.chars().anyMatch(c -> c < 0x20 || c == 0x7f); }
}
