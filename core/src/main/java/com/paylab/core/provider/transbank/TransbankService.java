package com.paylab.core.provider.transbank;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.paylab.core.config.Props;
import com.paylab.core.merchant.Merchant;
import com.paylab.core.merchant.MerchantRepo;
import com.paylab.core.obs.Events;
import com.paylab.core.provider.ProviderRefs;
import com.paylab.core.security.ApiException;
import com.paylab.core.session.SessionRow;
import com.paylab.core.session.SessionService;
import com.paylab.core.util.Crypto;
import java.io.IOException;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.context.annotation.Lazy;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Logica de Webpay Plus REST v1.2 sobre el nucleo.
 *
 * <p>Modelo (decision de laboratorio, ver docs/providers/transbank.md "Cierre de puntos abiertos"): la sesion canonica queda
 * APPROVED/DECLINED cuando el cliente paga en la pagina alojada (la autorizacion ya ocurrio), pero hacia el comercio la
 * transaccion sigue INITIALIZED hasta que el comercio hace commit; el commit fija el estado final (AUTHORIZED o FAILED).
 * Si no hay commit en la ventana, se aborta (commit => 422 "aborted") y una autorizacion pendiente se reversa sola.
 * El estado propio de Transbank vive en ProviderRefs.data (kind "token"); todo cambio se hace con bloqueo por token.
 */
@Service
public class TransbankService {
    private static final ObjectMapper STRICT = new ObjectMapper()
            .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION).enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    private static final TypeReference<Map<String, Object>> MAP = new TypeReference<>() {};
    static final String MSG_WHILE_AUTHORIZING = "Invalid status '10' for transaction while authorizing. Commerce will be notified by webpay to authorize";
    static final String MSG_ABORTED = "Transaction has an invalid finished state: aborted";

    private final SessionService sessions; private final ProviderRefs refs; private final JdbcClient db; private final ObjectMapper om;
    private final Props props; private final MerchantRepo merchants; private final TransbankService self;
    /** [LAB] plazo entre el retorno/autorizacion y el commit (la doc no lo precisa; ver ficha). */
    final long commitWindowMs;
    /** [DOC] reversa: antes de 3 h desde la confirmacion. */
    final long reverseWindowMs;
    /** [DOC] timeout del formulario: 4 min produccion, 10 min integracion. [LAB] por defecto el de integracion. */
    final long formTimeoutSec;

    public TransbankService(SessionService sessions, ProviderRefs refs, JdbcClient db, ObjectMapper om, Props props, MerchantRepo merchants,
                           @Lazy TransbankService self) {
        this.self = self; this.sessions = sessions; this.refs = refs; this.db = db; this.om = om; this.props = props; this.merchants = merchants;
        commitWindowMs = envLong("TRANSBANK_COMMIT_WINDOW_SECONDS", 300, 5, 86_400) * 1000;
        reverseWindowMs = envLong("TRANSBANK_REVERSE_WINDOW_MINUTES", 180, 1, 10_080) * 60_000;
        formTimeoutSec = envLong("TRANSBANK_FORM_TIMEOUT_SECONDS", 600, 30, 3_600);
    }
    private static long envLong(String k, long def, long min, long max) {
        try { String v = System.getenv(k); return v == null || v.isBlank() ? def : Math.min(max, Math.max(min, Long.parseLong(v.trim()))); }
        catch (NumberFormatException e) { return def; }
    }

    // ------------------------------------------------------------------ entrada JSON estricta
    private JsonNode parse(byte[] raw, String contentType, Set<String> allowed) {
        if (contentType == null || !contentType.toLowerCase().startsWith("application/json")) throw new TbkException(415, "Unsupported Media Type");
        if (raw == null || raw.length == 0 || raw.length > 8192) throw new TbkException(400, "Bad Request");
        JsonNode n;
        try { n = STRICT.readTree(raw); } catch (IOException e) { throw new TbkException(400, "Malformed JSON"); }
        if (n == null || !n.isObject()) throw new TbkException(400, "Malformed JSON");
        n.fieldNames().forEachRemaining(f -> { if (!allowed.contains(f)) throw new TbkException(400, "Unexpected field"); });
        return n;
    }
    private static String text(JsonNode n, String f) {
        JsonNode v = n.get(f);
        if (v == null || v.isNull()) throw new TbkException(422, f + " is required");
        if (!v.isTextual()) throw new TbkException(422, "Invalid value for " + f);
        return v.asText();
    }
    /** Monto CLP: entero (sin decimales), 1..MAX_AMOUNT. */
    private static long amount(JsonNode n, String f) {
        JsonNode v = n.get(f);
        if (v == null || v.isNull()) throw new TbkException(422, f + " is required");
        if (!v.isIntegralNumber() || !v.canConvertToLong()) throw new TbkException(422, "Invalid value for " + f);
        long a = v.asLong();
        if (a < 1 || a > TbkRules.MAX_AMOUNT) throw new TbkException(422, "Invalid value for " + f);
        return a;
    }

    // ------------------------------------------------------------------ helpers de estado
    private void lock(String token) {
        db.sql("SELECT count(*) FROM (SELECT pg_advisory_xact_lock(hashtext(?))) x").param("tbk:" + token).query(Long.class).single();
    }
    private ProviderRefs.Ref load(Merchant m, String token) {
        if (!TbkRules.validToken(token)) throw new TbkException(422, "Invalid value for token");
        var r = refs.find(TbkRules.PROFILE, TbkRules.TOKEN_KIND, token, m.id());
        if (r.isEmpty()) {
            // otro comercio responde EXACTAMENTE igual que un token inexistente; solo el evento distingue el alcance
            boolean other = refs.findAny(TbkRules.PROFILE, TbkRules.TOKEN_KIND, token).isPresent();
            Events.log("session_not_found", "profile", TbkRules.PROFILE, "merchant_id", m.id(), "scope", other ? "other_merchant" : "unknown");
            throw new TbkException(404, "Transaction not found");
        }
        return r.get();
    }
    private SessionRow session(ProviderRefs.Ref r, String merchantId) {
        return sessions.find(r.sessionId(), merchantId).orElseThrow(() -> new TbkException(404, "Transaction not found"));
    }
    private long finalizedMs(String sessionId) {
        return db.sql("SELECT (extract(epoch from updated_at)*1000)::bigint FROM payment_sessions WHERE id=?").param(sessionId).query(Long.class).single();
    }
    private void save(ProviderRefs.Ref r, Map<String, String> d) { refs.put(TbkRules.PROFILE, TbkRules.TOKEN_KIND, r.ref(), r.sessionId(), r.merchantId(), d); }
    private static long num(Map<String, String> d, String k) { return Long.parseLong(d.getOrDefault(k, "0")); }
    private static boolean committed(Map<String, String> d) { return d.containsKey("committed_ms"); }
    private String json(Object o) { try { return om.writeValueAsString(o); } catch (IOException e) { throw new IllegalStateException(e); } }
    private Map<String, Object> readBody(String s) { try { return om.readValue(s, MAP); } catch (IOException e) { throw new IllegalStateException(e); } }

    private enum Phase { OPEN, FINAL, ABORTED }
    private static Phase phase(SessionRow s) {
        return switch (s.status()) {
            case "CREATED", "PENDING_AUTH", "THREEDS_REQUIRED" -> Phase.OPEN;
            case "APPROVED", "DECLINED", "ERROR", "REFUNDED" -> Phase.FINAL;
            default -> Phase.ABORTED; // CANCELLED, EXPIRED
        };
    }

    // ------------------------------------------------------------------ crear
    @Transactional
    public Map<String, Object> create(Merchant m, byte[] raw, String contentType) {
        JsonNode n = parse(raw, contentType, Set.of("buy_order", "session_id", "amount", "return_url"));
        String buy = text(n, "buy_order"), sid = text(n, "session_id"), ret = text(n, "return_url"); long amt = amount(n, "amount");
        if (!TbkRules.validBuyOrder(buy)) throw new TbkException(422, "Invalid value for buy_order");
        if (!TbkRules.validSessionId(sid)) throw new TbkException(422, "Invalid value for session_id");
        if (ret.isBlank() || ret.length() > TbkRules.RETURN_URL_MAX) throw new TbkException(422, "Invalid value for return_url");
        SessionService.Result res;
        try { res = sessions.create(m, Crypto.id("tbk"), new SessionService.CreateReq(buy, amt, "CLP", ret, null)); }
        catch (ApiException e) { // return_url solo a hosts registrados del comercio (mismo criterio del nucleo)
            throw new TbkException(422, switch (e.code) {
                case "invalid_return_url" -> "Invalid value for return_url";
                case "invalid_amount" -> "Invalid value for amount";
                case "invalid_reference" -> "Invalid value for buy_order";
                default -> "The request could not be processed"; });
        }
        String sessionId = String.valueOf(res.body().get("id")); long now = System.currentTimeMillis();
        // [DOC] vigencia del token: 5 minutos para iniciar el pago (el nucleo usa 30 min por defecto)
        db.sql("UPDATE payment_sessions SET expires_at = now() + (? * interval '1 millisecond') WHERE id=? AND status='CREATED'")
          .params(TbkRules.TOKEN_TTL_MS, sessionId).update();
        String token = Crypto.hex(Crypto.random(32)); // 64 caracteres opacos
        Map<String, String> d = new HashMap<>();
        d.put("buy_order", buy); d.put("session_id", sid); d.put("created_ms", String.valueOf(now)); d.put("amount", String.valueOf(amt));
        d.put("deferred", "true".equals(merchants.config(m).get("deferred")) ? "1" : "0");
        refs.put(TbkRules.PROFILE, TbkRules.TOKEN_KIND, token, sessionId, m.id(), d);
        Events.log("transbank_session_created", "session_id", sessionId, "merchant_id", m.id(), "amount", amt);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("token", token); out.put("url", props.publicBaseUrl() + "/transbank/webpayserver/initTransaction");
        return out;
    }

    // ------------------------------------------------------------------ formulario (navegador del cliente)
    /** Recibe token_ws por POST (formulario [DOC]) y devuelve la URL de la pagina de pago alojada. El token es la credencial del cliente. */
    @Transactional(noRollbackFor = TbkException.class)
    public String openForm(String token) {
        if (!TbkRules.validToken(token)) throw new TbkException(400, "Invalid token");
        var ref = refs.findAny(TbkRules.PROFILE, TbkRules.TOKEN_KIND, token);
        if (ref.isEmpty()) { Events.log("transbank_form_rejected", "reason", "unknown_token"); throw new TbkException(400, "Invalid token"); }
        ProviderRefs.Ref r = ref.get(); Map<String, String> d = new HashMap<>(r.data());
        SessionRow s = sessions.findAny(r.sessionId()).orElseThrow(() -> new TbkException(400, "Invalid token"));
        long now = System.currentTimeMillis();
        if (!d.containsKey("form_opened_ms")) {
            if (now > num(d, "created_ms") + TbkRules.TOKEN_TTL_MS || !"CREATED".equals(s.status())) {
                Events.log("transbank_form_rejected", "reason", "token_expired_or_unusable", "session_id", s.id());
                throw new TbkException(400, "Token expired");
            }
            d.put("form_opened_ms", String.valueOf(now)); save(r, d);
            // [DOC] timeout del formulario: luego se aborta automaticamente (la sesion expira)
            db.sql("UPDATE payment_sessions SET expires_at = now() + (? * interval '1 second') WHERE id=? AND status='CREATED'").params(formTimeoutSec, s.id()).update();
            Events.log("transbank_form_opened", "session_id", s.id(), "merchant_id", r.merchantId());
        }
        return props.publicBaseUrl() + "/checkout/" + s.id() + "?t=" + sessions.checkoutToken(s.id());
    }

    // ------------------------------------------------------------------ cuerpos de respuesta
    private Map<String, Object> resultBody(SessionRow s, Map<String, String> d, boolean authorized, String status, long nowMs) {
        var rows = db.sql("SELECT bin,last4,three_ds,response_code,auth_code,(token IS NOT NULL) FROM payment_attempts WHERE session_id=? ORDER BY created_at DESC")
                .param(s.id()).query((rs, i) -> new String[]{rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4), rs.getString(5), rs.getString(6)}).list();
        String[] card = rows.stream().filter(x -> "t".equals(x[5]) || "true".equals(x[5])).findFirst().orElse(null);
        String[] last = rows.isEmpty() ? null : rows.get(0);
        Map<String, Object> b = new LinkedHashMap<>();
        b.put("vci", TbkRules.vci(card == null ? null : card[2]));
        b.put("amount", s.amount()); b.put("status", status);
        b.put("buy_order", d.get("buy_order")); b.put("session_id", d.get("session_id"));
        if (card != null) b.put("card_detail", Map.of("card_number", card[1]));
        b.put("accounting_date", TbkRules.accountingDate(nowMs));
        b.put("transaction_date", TbkRules.transactionDate(num(d, "created_ms")));
        if (authorized && card != null && card[4] != null) b.put("authorization_code", card[4]);
        if (card != null) b.put("payment_type_code", TbkRules.paymentType(card[0], card[1]));
        b.put("response_code", authorized ? 0 : TbkRules.rejectionCode(last == null ? null : last[3], null, s.status()));
        b.put("installments_number", 0);
        return b;
    }
    /** Estado visible para el comercio. [LAB] INITIALIZED hasta el commit (JSON minimo: sin datos de autorizacion). */
    private Map<String, Object> statusView(SessionRow s, Map<String, String> d) {
        if (!d.containsKey("commit_body")) {
            Map<String, Object> b = new LinkedHashMap<>();
            b.put("amount", s.amount()); b.put("status", "INITIALIZED");
            b.put("buy_order", d.get("buy_order")); b.put("session_id", d.get("session_id"));
            b.put("transaction_date", TbkRules.transactionDate(num(d, "created_ms")));
            return b;
        }
        Map<String, Object> b = readBody(d.get("commit_body"));
        String st = d.getOrDefault("status", String.valueOf(b.get("status")));
        b.put("status", st);
        if (Set.of("NULLIFIED", "PARTIALLY_NULLIFIED", "REVERSED").contains(st)) b.put("balance", num(d, "balance"));
        return b;
    }

    // ------------------------------------------------------------------ reconciliacion perezosa (plazos)
    /** Aplica los plazos vencidos: autorizacion sin commit => reversa automatica; captura diferida vencida => se libera la retencion. */
    private void reconcile(ProviderRefs.Ref r, Map<String, String> d, SessionRow s, long now) {
        if (!committed(d) && !d.containsKey("aborted") && "APPROVED".equals(s.status()) && now - finalizedMs(s.id()) > commitWindowMs) {
            d.put("commit_body", json(resultBody(s, d, true, "REVERSED", now)));
            d.put("status", "REVERSED"); d.put("balance", "0"); d.put("aborted", "1");
            reverseLedger(s, s.amount()); markRefunded(s);
            save(r, d);
            Events.log("transbank_auto_reversed", "session_id", s.id(), "merchant_id", r.merchantId(), "reason", "no_commit");
        } else if (committed(d) && "1".equals(d.get("deferred")) && "AUTHORIZED".equals(d.get("status")) && now - num(d, "committed_ms") > TbkRules.CAPTURE_WINDOW_MS) {
            d.put("status", "REVERSED"); d.put("balance", "0"); d.put("capture_lapsed", "1");
            reverseLedger(s, s.amount()); markRefunded(s);
            save(r, d);
            Events.log("transbank_auto_reversed", "session_id", s.id(), "merchant_id", r.merchantId(), "reason", "capture_period_exceeded");
        }
    }
    private void reverseLedger(SessionRow s, long amount) {
        if (amount < 1) return;
        db.sql("INSERT INTO ledger_entries(session_id,account,debit,credit,currency) VALUES(?,?,?,0,?)").params(s.id(), "merchant_payable:" + s.merchantId(), amount, s.currency()).update();
        db.sql("INSERT INTO ledger_entries(session_id,account,debit,credit,currency) VALUES(?,?,0,?,?)").params(s.id(), "customer_funds_clearing", amount, s.currency()).update();
    }
    private void markRefunded(SessionRow s) {
        db.sql("UPDATE payment_sessions SET status='REFUNDED', updated_at=now() WHERE id=? AND status='APPROVED'").param(s.id()).update();
    }

    // ------------------------------------------------------------------ commit
    @Transactional(noRollbackFor = TbkException.class)
    public Map<String, Object> commit(Merchant m, String token) {
        if (!TbkRules.validToken(token)) throw new TbkException(422, "Invalid value for token");
        lock(token);
        ProviderRefs.Ref r = load(m, token); Map<String, String> d = new HashMap<>(r.data());
        SessionRow s = session(r, m.id()); long now = System.currentTimeMillis();
        reconcile(r, d, s, now);
        if (committed(d)) {
            // [LAB] commit repetido: devuelve el mismo resultado mientras nada lo haya cambiado (observado en logs de plugins oficiales);
            // si ya hubo reversa/anulacion/captura, 422. Nunca vuelve a autorizar ni a mover dinero.
            if (d.get("commit_status").equals(d.get("status"))) {
                Events.log("transbank_commit_replay", "session_id", s.id(), "merchant_id", m.id());
                return readBody(d.get("commit_body"));
            }
            throw new TbkException(422, "Transaction has an invalid finished state: " + d.get("status").toLowerCase());
        }
        if (d.containsKey("aborted")) throw new TbkException(422, MSG_ABORTED);
        Phase p = phase(s);
        if (p == Phase.OPEN) { Events.log("transbank_commit_rejected", "reason", "not_authorized_yet", "session_id", s.id()); throw new TbkException(422, MSG_WHILE_AUTHORIZING); }
        if (p == Phase.ABORTED || now - finalizedMs(s.id()) > commitWindowMs) { Events.log("transbank_commit_rejected", "reason", "aborted", "session_id", s.id()); throw new TbkException(422, MSG_ABORTED); }
        boolean ok = "APPROVED".equals(s.status());
        String st = ok ? "AUTHORIZED" : "FAILED";
        Map<String, Object> body = resultBody(s, d, ok, st, now);
        d.put("commit_body", json(body)); d.put("committed_ms", String.valueOf(now)); d.put("commit_status", st); d.put("status", st);
        d.put("balance", String.valueOf(s.amount()));
        save(r, d);
        Events.log("transbank_commit", "session_id", s.id(), "merchant_id", m.id(), "status", st);
        return body;
    }

    // ------------------------------------------------------------------ status
    @Transactional(noRollbackFor = TbkException.class)
    public Map<String, Object> status(Merchant m, String token) {
        if (!TbkRules.validToken(token)) throw new TbkException(422, "Invalid value for token");
        lock(token);
        ProviderRefs.Ref r = load(m, token); Map<String, String> d = new HashMap<>(r.data());
        long now = System.currentTimeMillis();
        if (now > num(d, "created_ms") + TbkRules.STATUS_WINDOW_MS) throw new TbkException(422, "The transaction is outside the 7 day query window");
        SessionRow s = session(r, m.id());
        reconcile(r, d, s, now);
        Events.log("transbank_status", "session_id", s.id(), "merchant_id", m.id());
        return statusView(s, d);
    }

    // ------------------------------------------------------------------ refund
    @Transactional(noRollbackFor = TbkException.class)
    public Map<String, Object> refund(Merchant m, String token, byte[] raw, String contentType) {
        if (!TbkRules.validToken(token)) throw new TbkException(422, "Invalid value for token");
        lock(token);
        ProviderRefs.Ref r = load(m, token); Map<String, String> d = new HashMap<>(r.data());
        JsonNode n = parse(raw, contentType, Set.of("amount", "commerce_code", "buy_order"));
        long amt = amount(n, "amount");
        if (n.has("commerce_code") && !m.lookupKey().equals(n.get("commerce_code").asText())) throw new TbkException(422, "Invalid value for commerce_code");
        if (n.has("buy_order") && !d.get("buy_order").equals(n.get("buy_order").asText())) throw new TbkException(422, "Invalid value for buy_order");
        SessionRow s = session(r, m.id()); long now = System.currentTimeMillis();
        reconcile(r, d, s, now);
        String status = committed(d) ? d.get("status") : (d.containsKey("aborted") ? "REVERSED" : "INITIALIZED");
        String ptype = committed(d) || d.containsKey("aborted") ? String.valueOf(readBody(d.get("commit_body")).getOrDefault("payment_type_code", "VN")) : "VN";
        long authorized = num(d, "amount"), balance = num(d, "balance");
        boolean deferredPending = "1".equals(d.get("deferred")) && "AUTHORIZED".equals(status);
        var dec = TbkRules.decideRefund(status, authorized, balance, ptype, num(d, "committed_ms"), now, amt, reverseWindowMs, deferredPending);
        if (!dec.ok()) { Events.log("transbank_refund_rejected", "session_id", s.id(), "merchant_id", m.id()); throw new TbkException(422, dec.error()); }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("type", dec.type());
        if (dec.type().equals("REVERSED")) {
            d.put("status", "REVERSED"); d.put("balance", "0");
            reverseLedger(s, balance); markRefunded(s);
        } else {
            long nb = balance - amt;
            d.put("status", nb == 0 ? "NULLIFIED" : "PARTIALLY_NULLIFIED"); d.put("balance", String.valueOf(nb));
            reverseLedger(s, amt); if (nb == 0) markRefunded(s);
            out.put("authorization_code", String.format("%06d", new java.security.SecureRandom().nextInt(1_000_000)));
            out.put("authorization_date", TbkRules.authorizationDate(now));
            out.put("nullified_amount", amt); out.put("balance", nb); out.put("response_code", 0);
        }
        save(r, d);
        Events.log("transbank_refund", "session_id", s.id(), "merchant_id", m.id(), "type", dec.type(), "amount", amt);
        return out;
    }

    // ------------------------------------------------------------------ captura diferida
    @Transactional(noRollbackFor = TbkException.class)
    public Map<String, Object> capture(Merchant m, String token, byte[] raw, String contentType) {
        if (!TbkRules.validToken(token)) throw new TbkException(422, "Invalid value for token");
        lock(token);
        ProviderRefs.Ref r = load(m, token); Map<String, String> d = new HashMap<>(r.data());
        JsonNode n = parse(raw, contentType, Set.of("buy_order", "authorization_code", "capture_amount"));
        String buy = text(n, "buy_order"), code = text(n, "authorization_code"); long cap = amount(n, "capture_amount");
        SessionRow s = session(r, m.id()); long now = System.currentTimeMillis();
        reconcile(r, d, s, now);
        if (!"1".equals(d.get("deferred"))) throw new TbkException(422, "Transaction does not support deferred capture");
        String st = d.getOrDefault("status", "INITIALIZED");
        if ("REVERSED".equals(st) && d.containsKey("capture_lapsed")) throw new TbkException(422, "Capture period exceeded");
        if (st.equals("CAPTURED")) throw new TbkException(422, "Transaction already captured");
        if (st.equals("REVERSED") || st.equals("NULLIFIED")) throw new TbkException(422, "Transaction already reversed");
        if (!st.equals("AUTHORIZED")) throw new TbkException(422, "Transaction is not authorized");
        Map<String, Object> body = readBody(d.get("commit_body"));
        if (!d.get("buy_order").equals(buy)) throw new TbkException(422, "Invalid value for buy_order");
        if (!Crypto.ctEquals(String.valueOf(body.get("authorization_code")), code)) throw new TbkException(422, "Invalid value for authorization_code");
        if (cap > s.amount()) throw new TbkException(422, "Capture amount is bigger than authorized");
        d.put("status", "CAPTURED"); d.put("balance", String.valueOf(cap)); d.put("captured", String.valueOf(cap));
        reverseLedger(s, s.amount() - cap); // lo no capturado se libera
        save(r, d);
        Events.log("transbank_capture", "session_id", s.id(), "merchant_id", m.id(), "amount", cap);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("token", token); out.put("authorization_code", code); out.put("authorization_date", TbkRules.authorizationDate(now));
        out.put("captured_amount", cap); out.put("response_code", 0);
        return out;
    }

    // ------------------------------------------------------------------ barrido
    /** Aplica reversa automatica a autorizaciones sin commit vencidas aunque nadie consulte (consistencia del libro contable). */
    @Scheduled(fixedDelay = 60_000)
    public void sweep() {
        try {
            List<String[]> due = db.sql("""
                SELECT r.ref, r.merchant_id FROM provider_refs r JOIN payment_sessions s ON s.id=r.session_id
                WHERE r.profile='transbank' AND r.kind='token' AND s.status='APPROVED'
                  AND s.updated_at < now() - (? * interval '1 millisecond') AND (r.data::jsonb ->> 'committed_ms') IS NULL
                  AND (r.data::jsonb ->> 'aborted') IS NULL LIMIT 100""")
                .param(commitWindowMs).query((rs, i) -> new String[]{rs.getString(1), rs.getString(2)}).list();
            for (String[] x : due) {
                Merchant m = merchants.find(x[1]).orElse(null);
                if (m != null) try { self.status(m, x[0]); } catch (TbkException ignored) { /* el siguiente ciclo reintenta */ }
            }
        } catch (RuntimeException e) { Events.log("transbank_sweep_error", "type", e.getClass().getSimpleName()); }
    }
}
