package com.paylab.core.provider.mercadopago;

import static com.paylab.core.provider.mercadopago.MpPayments.PROFILE;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.paylab.core.config.Props;
import com.paylab.core.checkout.CheckoutService;
import com.paylab.core.merchant.Merchant;
import com.paylab.core.obs.Events;
import com.paylab.core.provider.ProviderRefs;
import com.paylab.core.security.ApiException;
import com.paylab.core.session.SessionRow;
import com.paylab.core.session.SessionService;
import com.paylab.core.util.Crypto;
import com.paylab.core.util.Luhn;
import com.paylab.core.vault.CardVault;
import java.math.BigDecimal;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.OffsetDateTime;
import java.time.YearMonth;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Logica de los endpoints de Mercado Pago sobre el nucleo canonico. */
@Service
public class MpService {
    record Resp(int status, Map<String, Object> body) {}
    static final Set<String> CURRENCIES = Set.of("COP", "USD", "CLP", "MXN", "BRL", "ARS", "PEN");
    static final Pattern EXT_REF = Pattern.compile("[A-Za-z0-9_-]{1,64}");
    static final Pattern IDEM = Pattern.compile("[A-Za-z0-9._:-]{1,60}");
    static final Pattern EMAIL = Pattern.compile("[^@\\s]{1,64}@[^@\\s]{1,189}\\.[^@\\s.]{2,}");
    static final long IDEM_WINDOW_MS = 24L * 3600 * 1000;     // decision de laboratorio (la doc no publica la ventana)
    static final long CARD_TOKEN_TTL_S = 30 * 60;              // decision de laboratorio
    private static final BigDecimal MAX_MAJOR = new BigDecimal("999999.99");

    private final SessionService sessions; private final CheckoutService checkout; private final CardVault vault;
    private final MpPayments payments; private final ProviderRefs refs; private final Props props; private final JdbcClient db; private final ObjectMapper om;
    public MpService(SessionService s, CheckoutService c, CardVault v, MpPayments p, ProviderRefs r, Props props, JdbcClient db, ObjectMapper om) {
        sessions = s; checkout = c; vault = v; payments = p; refs = r; this.props = props; this.db = db; this.om = om;
    }

    // ---------- validaciones ----------
    static MpException bad(String error, String msg) { return MpException.bad(error, msg, 1); }

    static String text(JsonNode n, String field, int min, int max, String error) {
        JsonNode v = n.get(field);
        if (v == null || v.isNull()) { if (min == 0) return null; throw bad(error, field + " is required"); }
        if (!v.isTextual() || v.asText().length() < min || v.asText().length() > max) throw bad(error, field + " is invalid");
        return v.asText();
    }
    /** Importe en unidades mayores: numero o cadena decimal, >0, max 2 decimales y dentro del limite del nucleo. */
    static BigDecimal money(JsonNode v, String field, int code) {
        BigDecimal b;
        try {
            if (v == null || v.isNull()) throw new NumberFormatException();
            if (v.isNumber()) b = v.decimalValue(); else if (v.isTextual() && v.asText().length() <= 20) b = new BigDecimal(v.asText().trim()); else throw new NumberFormatException();
        } catch (NumberFormatException e) { throw MpException.bad("bad_request", field + " is invalid", code); }
        if (b.signum() <= 0 || b.stripTrailingZeros().scale() > 2 || b.compareTo(MAX_MAJOR) > 0)
            throw MpException.bad("bad_request", field + " is invalid", code);
        return b;
    }
    static int integer(JsonNode v, int min, int max, String msg, int code) {
        try {
            long x;
            if (v != null && v.isIntegralNumber()) x = v.asLong(); else if (v != null && v.isTextual() && v.asText().matches("\\d{1,6}")) x = Long.parseLong(v.asText()); else throw new NumberFormatException();
            if (x < min || x > max) throw new NumberFormatException();
            return (int) x;
        } catch (NumberFormatException e) { throw MpException.bad("bad_request", msg, code); }
    }
    /** Mismo criterio que SessionService: solo hosts registrados del comercio. */
    static String backUrl(Merchant m, JsonNode b, String key) {
        JsonNode v = b == null ? null : b.get(key);
        if (v == null || v.isNull()) return null;
        try {
            if (!v.isTextual() || v.asText().length() > 2048) throw new IllegalArgumentException();
            URI u = URI.create(v.asText());
            boolean ok = ("https".equals(u.getScheme()) || "http".equals(u.getScheme())) && u.getHost() != null && u.getUserInfo() == null
                    && List.of(m.returnHosts().split(",")).contains(u.getHost());
            if (!ok) throw new IllegalArgumentException();
            return v.asText();
        } catch (IllegalArgumentException e) { throw bad("invalid_back_urls", "back_urls." + key + " is not allowed for this merchant"); }
    }
    /** notification_url: en el real no se valida; en el lab solo se acepta el origen (esquema+host+puerto) registrado. Destino real = URL registrada. */
    static String notificationUrl(Merchant m, JsonNode b, int code, String error) {
        JsonNode v = b.get("notification_url");
        if (v == null || v.isNull()) return null;
        try {
            if (!v.isTextual() || v.asText().length() > 248) throw new IllegalArgumentException();
            URI u = URI.create(v.asText()), reg = URI.create(m.webhookUrl());
            boolean ok = u.getHost() != null && u.getUserInfo() == null && u.getScheme() != null && u.getScheme().equals(reg.getScheme())
                    && u.getHost().equalsIgnoreCase(reg.getHost()) && u.getPort() == reg.getPort();
            if (!ok) throw new IllegalArgumentException();
            return v.asText();
        } catch (IllegalArgumentException e) { throw MpException.bad(error, "notification_url is invalid", code); }
    }

    // ---------- Checkout Pro ----------
    public Resp createPreference(Merchant m, JsonNode b) {
        JsonNode items = b.get("items");
        if (items == null || !items.isArray() || items.isEmpty() || items.size() > 50) throw bad("invalid_items", "items must be a non-empty array (max 50)");
        String cur = null; BigDecimal total = BigDecimal.ZERO; List<Map<String, Object>> outItems = new ArrayList<>(); String firstTitle = null;
        for (JsonNode it : items) {
            if (!it.isObject()) throw bad("invalid_items", "each item must be an object");
            String id = text(it, "id", 1, 256, "invalid_items"), title = text(it, "title", 1, 256, "invalid_items");
            int qty = integer(it.get("quantity"), 1, 9999, "quantity is invalid", 1);
            BigDecimal price = money(it.get("unit_price"), "unit_price", 1);
            String c = text(it, "currency_id", 0, 3, "invalid_items");
            if (c == null) c = "COP";
            if (!CURRENCIES.contains(c) || (cur != null && !cur.equals(c))) throw bad("invalid_items", "currency_id is invalid");
            cur = c; total = total.add(price.multiply(BigDecimal.valueOf(qty)));
            if (firstTitle == null) firstTitle = title;
            Map<String, Object> o = new LinkedHashMap<>();
            o.put("id", id); o.put("title", title); o.put("description", text(it, "description", 0, 256, "invalid_items"));
            o.put("quantity", qty); o.put("currency_id", c); o.put("unit_price", price);
            outItems.add(o);
        }
        if (total.compareTo(MAX_MAJOR) > 0) throw bad("invalid_items", "total amount is too large");
        long minor = total.movePointRight(2).longValueExact();

        JsonNode bu = b.get("back_urls");
        if (bu != null && !bu.isNull() && !bu.isObject()) throw bad("invalid_back_urls", "back_urls must be an object");
        String success = backUrl(m, bu, "success"), failure = backUrl(m, bu, "failure"), pending = backUrl(m, bu, "pending");
        String auto = text(b, "auto_return", 0, 16, "invalid_auto_return");
        if (auto != null && !auto.equals("approved") && !auto.equals("all")) throw bad("invalid_auto_return", "auto_return invalid");
        if (auto != null && success == null) throw bad("invalid_auto_return", "auto_return invalid. back_url.success must be defined");
        String ext = text(b, "external_reference", 0, 64, "invalid_external_reference");
        if (ext != null && !EXT_REF.matcher(ext).matches()) throw bad("invalid_external_reference", "external_reference accepts letters, digits, - and _ (max 64)");
        String notif = notificationUrl(m, b, 4020, "invalid_notification_url");
        String email = null;
        JsonNode payer = b.get("payer");
        if (payer != null && !payer.isNull()) {
            if (!payer.isObject()) throw bad("invalid_payer", "payer must be an object");
            email = text(payer, "email", 0, 254, "invalid_payer");
            if (email != null && !EMAIL.matcher(email).matches()) throw bad("invalid_payer", "payer.email is invalid");
        }
        boolean expires = b.path("expires").asBoolean(false);
        String from = text(b, "expiration_date_from", 0, 40, "invalid_expiration_date_from"), to = text(b, "expiration_date_to", 0, 40, "invalid_expiration_date_to");
        try { if (from != null) OffsetDateTime.parse(from); } catch (Exception e) { throw bad("invalid_expiration_date_from", "expiration_date_from is invalid"); }
        try { if (to != null && !OffsetDateTime.parse(to).isAfter(OffsetDateTime.now())) throw new IllegalArgumentException(); }
        catch (Exception e) { throw bad("invalid_expiration_date_to", "expiration_date_to is invalid"); }

        String fallback = "https://" + m.returnHosts().split(",")[0] + "/";
        String reference = ext != null ? ext : "pref-" + Crypto.id("").substring(0, 20);
        var r = sessions.create(m, "mp-" + Crypto.id(""), new SessionService.CreateReq(reference, minor, cur, success != null ? success : fallback, failure));
        String sid = String.valueOf(r.body().get("id")), checkoutUrl = String.valueOf(r.body().get("checkout_url"));
        String prefId = m.lookupKey() + "-" + UUID.randomUUID();

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", prefId);
        out.put("collector_id", Long.parseLong(m.lookupKey()));
        out.put("items", outItems);
        if (payer != null && payer.isObject()) out.put("payer", Map.of("email", email == null ? "" : email));
        Map<String, Object> urls = new LinkedHashMap<>();
        urls.put("success", success); urls.put("pending", pending); urls.put("failure", failure);
        out.put("back_urls", urls);
        out.put("auto_return", auto);
        out.put("binary_mode", false);
        out.put("external_reference", ext);
        out.put("notification_url", notif);
        out.put("expires", expires);
        out.put("expiration_date_from", from); out.put("expiration_date_to", to);
        out.put("date_created", MpPayments.now());
        out.put("site_id", "MCO");
        out.put("operation_type", "regular_payment");
        out.put("init_point", checkoutUrl);
        out.put("sandbox_init_point", checkoutUrl);   // la doc dice no usarlo; en el lab apunta a la misma pagina alojada
        Map<String, String> d = new LinkedHashMap<>();
        try { d.put("response", om.writeValueAsString(out)); } catch (Exception e) { throw new IllegalStateException(e); }
        if (success != null) d.put("success", success); if (failure != null) d.put("failure", failure); if (pending != null) d.put("pending", pending);
        if (ext != null) d.put("external_reference", ext);
        if (notif != null) d.put("notification_url", notif);
        if (email != null) d.put("payer_email", email);
        d.put("description", firstTitle);
        refs.put(PROFILE, "preference", prefId, sid, m.id(), d);
        Events.log("mercadopago_preference_created", "session_id", sid, "merchant_id", m.id(), "preference_id", prefId, "amount", minor, "currency", cur);
        return new Resp(201, out);
    }

    @SuppressWarnings("unchecked")
    public Map<String, Object> getPreference(Merchant m, String id) {
        Optional<ProviderRefs.Ref> r = id.length() > 80 ? Optional.empty() : refs.find(PROFILE, "preference", id, m.id());
        if (r.isEmpty()) {
            Events.log("session_not_found", "profile", PROFILE, "merchant_id", m.id(), "scope",
                    id.length() <= 80 && refs.findAny(PROFILE, "preference", id).isPresent() ? "other_merchant" : "unknown");
            throw new MpException(404, "not_found", "Preference not found", null);
        }
        try { return om.readValue(r.get().data().get("response"), Map.class); } catch (Exception e) { throw new IllegalStateException(e); }
    }

    // ---------- Pagos ----------
    private ProviderRefs.Ref ownPayment(Merchant m, String idStr) {
        if (!idStr.matches("\\d{1,18}")) throw MpException.bad("bad_request", "Params Error", 1);
        String id = String.valueOf(Long.parseLong(idStr));
        Optional<ProviderRefs.Ref> r = refs.find(PROFILE, "payment", id, m.id());
        if (r.isEmpty()) {   // ajeno o inexistente: misma respuesta
            Events.log("session_not_found", "profile", PROFILE, "merchant_id", m.id(), "scope",
                    refs.findAny(PROFILE, "payment", id).isPresent() ? "other_merchant" : "unknown");
            throw MpException.notFound();
        }
        return r.get();
    }

    public Map<String, Object> getPayment(Merchant m, String idStr) {
        ProviderRefs.Ref r = ownPayment(m, idStr);
        SessionRow s = sessions.find(r.sessionId(), m.id()).orElseThrow(MpException::notFound);
        Events.log("mercadopago_payment_queried", "merchant_id", m.id(), "session_id", s.id());
        return withChallenge(payments.view(s, r.ref(), m), s);
    }

    /** PUT /v1/payments/{id} {"status":"cancelled"}: unico cambio soportado (cancelar pagos pendientes). */
    public Map<String, Object> cancelPayment(Merchant m, String idStr, JsonNode b) {
        if (!"cancelled".equals(b.path("status").asText(null))) throw MpException.bad("bad_request", "only status=cancelled is supported", 1);
        ProviderRefs.Ref r = ownPayment(m, idStr);
        SessionRow s = sessions.find(r.sessionId(), m.id()).orElseThrow(MpException::notFound);
        payments.updateData(r.ref(), s, "cancel_by", "collector");
        sessions.cancel(s.id(), m);   // ApiException 409 si ya no es cancelable
        Events.log("mercadopago_payment_cancelled", "merchant_id", m.id(), "session_id", s.id());
        return withChallenge(payments.view(sessions.find(s.id(), m.id()).orElseThrow(), r.ref(), m), s);
    }

    private Map<String, Object> withChallenge(Map<String, Object> v, SessionRow s) {
        if ("pending_challenge".equals(v.get("status_detail"))) {
            Map<String, Object> t = new LinkedHashMap<>();
            // El desafio se resuelve en la pagina 3DS alojada del nucleo (decision de laboratorio, sin creq/acs reales).
            t.put("external_resource_url", props.publicBaseUrl() + "/checkout/" + s.id() + "/3ds?t=" + sessions.checkoutToken(s.id()));
            v.put("three_ds_info", t);
        }
        return v;
    }

    /** Crea un pago directo con token de tarjeta. Idempotencia: ventana de 24 h (decision de laboratorio). */
    @Transactional
    public Resp createPayment(Merchant m, String idemKey, JsonNode b, String ip, String ua) {
        BigDecimal amount = money(b.get("transaction_amount"), "transaction_amount", 4037);
        int installments = integer(b.get("installments"), 1, 24, "installments is invalid", 4033);
        JsonNode payer = b.get("payer");
        String email = payer != null && payer.isObject() ? text(payer, "email", 0, 254, "bad_request") : null;
        if (email == null || !EMAIL.matcher(email).matches()) throw MpException.bad("bad_request", "payer.email is invalid", 4050);
        String token = b.path("token").isTextual() ? b.get("token").asText() : null;
        if (token == null || token.length() > 300) throw MpException.bad("bad_request", "token is required", 4000);
        String desc = text(b, "description", 0, 256, "bad_request");
        String ext = text(b, "external_reference", 0, 64, "bad_request");
        if (ext != null && !EXT_REF.matcher(ext).matches()) throw MpException.bad("bad_request", "external_reference is invalid", 1);
        if (b.has("capture") && !b.path("capture").asBoolean(true)) throw MpException.bad("bad_request", "deferred capture is not supported", 2077);
        String cur = text(b, "currency_id", 0, 3, "bad_request");
        if (cur == null) cur = "COP";
        if (!CURRENCIES.contains(cur)) throw MpException.bad("bad_request", "currency_id is invalid", 1);
        String notif = notificationUrl(m, b, 4020, "bad_request");

        String hash;
        try { hash = Crypto.sha256Hex(om.copy().enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS).writeValueAsString(om.treeToValue(b, Map.class))); }
        catch (Exception e) { throw MpException.bad("bad_request", "invalid body", 1); }

        // Serializa peticiones con la misma clave: la segunda ve el resultado de la primera.
        db.sql("SELECT 1 FROM (SELECT pg_advisory_xact_lock(hashtext(?))) t").param("mp-idem:" + m.id() + ":" + idemKey).query(Integer.class).single();
        String idemRef = m.id() + ":" + idemKey;
        Optional<ProviderRefs.Ref> prev = refs.find(PROFILE, "idem", idemRef, m.id());
        if (prev.isPresent() && System.currentTimeMillis() - Long.parseLong(prev.get().data().get("ts")) < IDEM_WINDOW_MS) {
            if (!Crypto.ctEquals(prev.get().data().get("hash"), hash)) {
                Events.log("mercadopago_idempotency_conflict", "merchant_id", m.id());
                throw new MpException(422, "unprocessable_entity", "Idempotency key already used.", null);
            }
            Events.log("mercadopago_idempotent_replay", "merchant_id", m.id(), "session_id", prev.get().sessionId());
            SessionRow s = sessions.find(prev.get().sessionId(), m.id()).orElseThrow(MpException::notFound);
            return new Resp(201, withChallenge(payments.view(s, prev.get().data().get("payment_id"), m), s));
        }

        // Token de tarjeta de un solo uso, ligado al comercio.
        CardTokenParts ct = verifyCardToken(m, token);
        if (refs.findAny(PROFILE, "token_used", ct.vaultToken).isPresent()) throw MpException.bad("bad_request", "Card token not found", 2006);

        long minor = amount.movePointRight(2).longValueExact();
        String reference = ext != null ? ext : "mp-" + Crypto.id("").substring(0, 20);
        String fallback = "https://" + m.returnHosts().split(",")[0] + "/";
        var created = sessions.create(m, "mp-" + Crypto.id(""), new SessionService.CreateReq(reference, minor, cur, fallback, null));
        String sid = String.valueOf(created.body().get("id"));
        SessionRow s = sessions.find(sid, m.id()).orElseThrow();
        refs.put(PROFILE, "token_used", ct.vaultToken, sid, m.id(), Map.of());
        Map<String, String> extra = new LinkedHashMap<>();
        extra.put("source", "api"); extra.put("installments", Integer.toString(installments)); extra.put("payer_email", email);
        if (desc != null) extra.put("description", desc);
        if (ext != null) extra.put("external_reference", ext);
        if (notif != null) extra.put("notification_url", notif);
        String pid = payments.ensurePayment(s, extra);
        Map<String, String> idem = new LinkedHashMap<>();
        idem.put("hash", hash); idem.put("payment_id", pid); idem.put("ts", Long.toString(System.currentTimeMillis()));
        refs.put(PROFILE, "idem", idemRef, sid, m.id(), idem);

        // El PAN nunca sale de la boveda salvo para el autorizador; el CVV no se conserva (el adquirente simulado no lo valida).
        var card = vault.detokenize(ct.vaultToken);
        checkout.pay(s, card.pan(), String.format("%02d/%02d", card.expMonth(), card.expYear() % 100), "000", ct.holder, ip, ua);
        SessionRow after = sessions.findAny(sid).orElse(s);
        Events.log("mercadopago_payment_created", "merchant_id", m.id(), "session_id", sid, "amount", minor, "currency", cur, "state", after.status());
        return new Resp(201, withChallenge(payments.view(after, pid, m), after));
    }

    // ---------- Tokens de tarjeta (lab: equivalente a POST /v1/card_tokens?public_key=) ----------
    record CardTokenParts(String vaultToken, String holder) {}

    private String mac(String merchantId, String tok, String exp, String name) {
        return Crypto.hmacHex(props.checkoutSecret().getBytes(StandardCharsets.UTF_8), "mpct:" + merchantId + ":" + tok + ":" + exp + ":" + name).substring(0, 32);
    }
    CardTokenParts verifyCardToken(Merchant m, String token) {
        String[] p = token.split("\\.");
        try {
            if (p.length != 4 || !p[0].matches("tok_[a-z2-7]{20,40}") || !Crypto.ctEquals(mac(m.id(), p[0], p[1], p[2]), p[3])
                    || Long.parseLong(p[1], 36) < System.currentTimeMillis() / 1000)
                throw new IllegalArgumentException();
            return new CardTokenParts(p[0], new String(Base64.getUrlDecoder().decode(p[2]), StandardCharsets.UTF_8));
        } catch (IllegalArgumentException e) { throw MpException.bad("bad_request", "Card token not found", 2006); }
    }

    public Resp createCardToken(Merchant m, JsonNode b) {
        String pan = text(b, "card_number", 12, 23, "bad_request").replaceAll("[ -]", "");
        String cvv = b.path("security_code").asText("");
        int month = integer(b.get("expiration_month"), 1, 12, "expiration_month is invalid", 1);
        int year = integer(b.get("expiration_year"), 0, 2100, "expiration_year is invalid", 1);
        if (year < 100) year += 2000;
        JsonNode ch = b.get("cardholder");
        String name = ch != null && ch.isObject() ? text(ch, "name", 1, 60, "bad_request") : null;
        if (name == null || !name.matches("[\\p{L} .'-]{1,60}")) throw MpException.bad("bad_request", "cardholder.name is invalid", 1);
        if (!Luhn.valid(pan)) throw MpException.bad("bad_request", "card_number is invalid", 1);
        if (!cvv.matches("\\d{3,4}")) throw MpException.bad("bad_request", "security_code is invalid", 1);   // se valida y se descarta
        if (YearMonth.of(year, month).isBefore(YearMonth.now())) throw MpException.bad("bad_request", "card is expired", 1);
        var t = vault.tokenize(pan, month, year);   // PAN directo a la boveda, sin logs
        long exp = System.currentTimeMillis() / 1000 + CARD_TOKEN_TTL_S;
        String e36 = Long.toString(exp, 36), nb = Base64.getUrlEncoder().withoutPadding().encodeToString(name.getBytes(StandardCharsets.UTF_8));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", t.token() + "." + e36 + "." + nb + "." + mac(m.id(), t.token(), e36, nb));
        out.put("first_six_digits", t.bin()); out.put("last_four_digits", t.last4());
        out.put("expiration_month", month); out.put("expiration_year", year);
        out.put("cardholder", Map.of("name", name));
        out.put("status", "active"); out.put("live_mode", false); out.put("luhn_validation", true);
        out.put("card_number_length", pan.length()); out.put("security_code_length", cvv.length());
        out.put("date_created", MpPayments.now());
        out.put("date_due", OffsetDateTime.ofInstant(java.time.Instant.ofEpochSecond(exp), ZoneOffset.UTC).format(MpPayments.ISO));
        Events.log("mercadopago_card_token_created", "merchant_id", m.id(), "bin", t.bin(), "last4", t.last4());
        return new Resp(201, out);
    }
}
