package com.paylab.core.provider.wompi;

import com.fasterxml.jackson.databind.JsonNode;
import com.paylab.core.ledger.LedgerService;
import com.paylab.core.merchant.Merchant;
import com.paylab.core.obs.Events;
import com.paylab.core.provider.ProviderRefs;
import com.paylab.core.security.ApiException;
import com.paylab.core.session.SessionRow;
import com.paylab.core.session.SessionService;
import com.paylab.core.util.Crypto;
import jakarta.annotation.PreDestroy;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import org.springframework.stereotype.Service;

/**
 * Casos de uso del perfil wompi: tokens de aceptacion, crear/consultar transacciones y metodos simulados (NEQUI, PSE, DAVIPLATA).
 * Una transaccion = sesion canonica + referencia externa (ProviderRefs kind "tx") con id opaco.
 */
@Service
public class WompiTransactions {
    static final String PROFILE = "wompi", KIND = "tx";
    /** Vigencia del acceptance_token: NO documentada por el proveedor. Decision de laboratorio: 30 min. */
    static final long ACCEPTANCE_TTL_SECONDS = 1800;
    static final long SIM_DELAY_MS = 2000;
    private static final DateTimeFormatter ISO_MS = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'").withZone(ZoneOffset.UTC);
    private static final Pattern REFERENCE = Pattern.compile("[A-Za-z0-9_-]{1,255}");
    private static final Pattern EMAIL = Pattern.compile("[^@\\s]{1,64}@[^@\\s]{1,190}\\.[^@\\s]{2,}");
    private static final Pattern HEX64 = Pattern.compile("[0-9a-fA-F]{64}");
    private static final SecureRandom RNG = new SecureRandom();
    static final String END_USER_POLICY = "END_USER_POLICY", PERSONAL_DATA_AUTH = "PERSONAL_DATA_AUTH";

    private final SessionService sessions; private final ProviderRefs refs; private final WompiViews views; private final LedgerService ledger;
    private final com.fasterxml.jackson.databind.ObjectMapper om;
    private final byte[] acceptanceKey;
    private final ScheduledExecutorService sim = Executors.newSingleThreadScheduledExecutor(r -> { Thread t = new Thread(r, "wompi-sim"); t.setDaemon(true); return t; });

    public WompiTransactions(SessionService s, ProviderRefs r, WompiViews v, LedgerService l, com.fasterxml.jackson.databind.ObjectMapper om) {
        sessions = s; refs = r; views = v; ledger = l; this.om = om;
        String k = System.getenv("WOMPI_ACCEPTANCE_SECRET");
        // Sin secreto configurado: clave aleatoria por proceso (los tokens emitidos dejan de valer al reiniciar; vigencia corta de todos modos).
        acceptanceKey = (k == null || k.isBlank()) ? Crypto.random(32) : k.getBytes(StandardCharsets.UTF_8);
    }
    @PreDestroy void stop() { sim.shutdownNow(); }

    // ------------------------------------------------------------------ aceptacion
    private String acceptanceToken(Merchant m, String type) {
        long now = Instant.now().getEpochSecond();
        return WompiCrypto.signJwt("{\"typ\":\"" + type + "\",\"mid\":\"" + m.id() + "\",\"jti\":\"" + Crypto.id("a_") + "\",\"iat\":" + now
                + ",\"exp\":" + (now + ACCEPTANCE_TTL_SECONDS) + "}", acceptanceKey);
    }
    /** Valida firma, tipo, comercio y exp. Cualquier fallo => false (misma respuesta: no se revela el motivo). */
    boolean acceptanceValid(Merchant m, String type, String token) {
        String json = WompiCrypto.verifyJwt(token, acceptanceKey);
        if (json == null) return false;
        try {
            JsonNode n = om.readTree(json);
            return type.equals(n.path("typ").asText()) && m.id().equals(n.path("mid").asText())
                    && n.path("exp").asLong(0) > Instant.now().getEpochSecond();
        } catch (Exception e) { return false; }
    }

    /** GET /merchants/info. Obtener un token nuevo en cada llamada (no se cachean). */
    public Map<String, Object> merchantInfo(WompiAuth.Ctx c) {
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("name", c.merchant().name()); d.put("legal_name", c.merchant().name());
        d.put("public_key", c.cfg().get("public_key")); d.put("active", true); d.put("accepted_currencies", List.of("COP"));
        d.put("presigned_acceptance", Map.of("acceptance_token", acceptanceToken(c.merchant(), END_USER_POLICY),
                "permalink", "https://paylab.invalid/legal/end-user-policy.pdf", "type", END_USER_POLICY));
        d.put("presigned_personal_data_auth", Map.of("acceptance_token", acceptanceToken(c.merchant(), PERSONAL_DATA_AUTH),
                "permalink", "https://paylab.invalid/legal/personal-data-auth.pdf", "type", PERSONAL_DATA_AUTH));
        return Map.of("data", d, "meta", Map.of());
    }

    // ------------------------------------------------------------------ validacion
    private static String text(JsonNode b, String f) { JsonNode n = b.get(f); return n != null && n.isTextual() ? n.asText() : null; }
    private static WompiError req(String f) { return WompiError.input(422, f, "El campo es requerido o tiene un tipo invalido"); }

    /** POST /transactions. */
    public Map<String, Object> create(WompiAuth.Ctx c, JsonNode b) {
        Merchant m = c.merchant();
        if (b == null || !b.isObject()) throw req("body");
        String acc = text(b, "acceptance_token"), pers = text(b, "accept_personal_auth");
        if (acc == null) throw req("acceptance_token");
        if (pers == null) throw req("accept_personal_auth");
        JsonNode amt = b.get("amount_in_cents");
        if (amt == null || !amt.isIntegralNumber() || !amt.canConvertToLong() || amt.asLong() < 1 || amt.asLong() > 99_999_999L)
            throw WompiError.input(422, "amount_in_cents", "Debe ser un entero positivo (max 99999999 en el laboratorio)");
        if (!"COP".equals(text(b, "currency"))) throw WompiError.input(422, "currency", "Solo se admite COP");
        String email = text(b, "customer_email");
        if (email == null || !EMAIL.matcher(email).matches()) throw req("customer_email");
        String reference = text(b, "reference");
        if (reference == null || !REFERENCE.matcher(reference).matches()) throw WompiError.input(422, "reference", "Referencia invalida (1..255, alfanumerica, - y _)");
        String sig = text(b, "signature");
        if (sig == null || !HEX64.matcher(sig).matches()) throw req("signature");
        String exp = b.has("expiration_time") ? text(b, "expiration_time") : null;
        if (b.has("expiration_time") && exp == null) throw req("expiration_time");
        if (exp != null) checkExpiration(exp);
        String redirect = b.has("redirect_url") ? text(b, "redirect_url") : null;
        if (b.has("redirect_url") && !b.get("redirect_url").isNull() && redirect == null) throw req("redirect_url");
        JsonNode pm = b.get("payment_method");
        if (pm == null || !pm.isObject() || text(pm, "type") == null) throw req("payment_method");

        // Tokens de aceptacion: ambos obligatorios (doc oficial: acceptance_token y accept_personal_auth en el cuerpo).
        if (!acceptanceValid(m, END_USER_POLICY, acc) || !acceptanceValid(m, PERSONAL_DATA_AUTH, pers)) {
            Events.log("wompi_acceptance_rejected", "merchant_id", m.id());
            throw WompiError.input(400, "acceptance_token", "Token de aceptacion invalido");
        }
        // Firma de integridad (SHA-256 simple). Comparacion en tiempo constante, hex sin distinguir mayusculas.
        String expected = WompiCrypto.integrity(reference, amt.asLong(), "COP", exp, c.cfg().get("integrity_secret"));
        if (!Crypto.ctEquals(expected, sig.toLowerCase(java.util.Locale.ROOT))) {
            Events.log("wompi_integrity_rejected", "merchant_id", m.id(), "amount", amt.asLong());
            throw WompiError.input(422, "signature", "La firma de integridad no coincide");
        }
        Pm method = parsePaymentMethod(pm, b);
        return open(m, reference, amt.asLong(), email, redirect, method);
    }

    private static void checkExpiration(String exp) {
        try {
            if (!Instant.parse(exp).isAfter(Instant.now())) throw new IllegalArgumentException();
        } catch (Exception e) { throw WompiError.input(422, "expiration_time", "Debe ser ISO 8601 UTC futuro (p. ej. 2030-06-09T20:28:50.000Z)"); }
    }

    /** Metodo de pago ya validado. simStatus != null => se resuelve solo (simulacion, sin pagina alojada). */
    record Pm(String type, String extra, String simStatus) {}

    private Pm parsePaymentMethod(JsonNode pm, JsonNode body) {
        String type = text(pm, "type");
        switch (type) {
            case "CARD" -> {
                // El PAN nunca entra por esta API: el pago de tarjeta se hace en la pagina alojada. No se implementa /tokens/cards.
                if (pm.has("token")) throw WompiError.input(422, "payment_method.token", "Los tokens de tarjeta no se soportan en el laboratorio: use la pagina de pago alojada");
                return new Pm("CARD", null, null);
            }
            case "NEQUI" -> {
                String ph = text(pm, "phone_number");
                if (ph == null || !ph.matches("3\\d{9}")) throw WompiError.input(422, "payment_method.phone_number", "Numero Nequi invalido");
                String s = ph.equals("3991111111") ? "APPROVED" : ph.equals("3992222222") ? "DECLINED" : "ERROR";
                return new Pm("NEQUI", "phone_number=******" + ph.substring(6), s);
            }
            case "PSE" -> {
                JsonNode ut = pm.get("user_type");
                if (ut == null || !ut.isIntegralNumber() || (ut.asInt() != 0 && ut.asInt() != 1)) throw WompiError.input(422, "payment_method.user_type", "Debe ser 0 o 1");
                String lt = text(pm, "user_legal_id_type");
                if (lt == null || !Set.of("CC", "CE", "NIT").contains(lt)) throw WompiError.input(422, "payment_method.user_legal_id_type", "CC, CE o NIT");
                String lid = text(pm, "user_legal_id");
                if (lid == null || !lid.matches("[0-9A-Za-z]{4,20}")) throw WompiError.input(422, "payment_method.user_legal_id", "Documento invalido");
                String code = text(pm, "financial_institution_code");
                if (code == null || !code.matches("[0-9A-Za-z]{1,10}")) throw WompiError.input(422, "payment_method.financial_institution_code", "Codigo de banco invalido");
                String pd = text(pm, "payment_description");
                if (pd == null || pd.isBlank() || pd.length() > 64) throw WompiError.input(422, "payment_method.payment_description", "1..64 caracteres");
                JsonNode cd = body.get("customer_data");
                if (cd == null || !cd.isObject() || text(cd, "phone_number") == null || text(cd, "full_name") == null)
                    throw WompiError.input(422, "customer_data", "phone_number y full_name son requeridos para PSE");
                String s = code.equals("1") ? "APPROVED" : code.equals("2") ? "DECLINED" : "ERROR";
                return new Pm("PSE", "financial_institution_code=" + code, s);
            }
            case "DAVIPLATA" -> {
                // Simplificacion de laboratorio: el OTP de pago unico viaja en payment_method.otp (la API real usa tokens/daviplata).
                String otp = text(pm, "otp");
                if (otp == null || !otp.matches("\\d{6}")) throw WompiError.input(422, "payment_method.otp", "OTP de 6 digitos");
                String s = switch (otp) { case "574829" -> "APPROVED"; case "932015", "186743" -> "DECLINED"; case "999999" -> "ERROR"; default -> "PENDING"; };
                return new Pm("DAVIPLATA", null, s);
            }
            default -> throw WompiError.input(422, "payment_method.type", "Metodo no soportado en el laboratorio");
        }
    }

    // ------------------------------------------------------------------ creacion
    /** Crea sesion canonica + transaccion PENDING. Usado por la API y por el web checkout. pm == null => tarjeta en pagina alojada. */
    public Map<String, Object> open(Merchant m, String reference, long amount, String email, String redirect, Pm pm) {
        if (pm == null) pm = new Pm("CARD", null, null);
        // Referencia unica por comercio: la clave de idempotencia del nucleo (merchant_id + clave) la hace atomica.
        String idem = "wompi-" + Crypto.sha256Hex(reference).substring(0, 48);
        String ret = redirect != null ? redirect : "http://" + m.returnHosts().split(",")[0] + "/";
        // La sesion canonica admite referencias de 64: se trunca; la referencia completa vive en ProviderRefs.
        var req = new SessionService.CreateReq(reference.length() > 64 ? reference.substring(0, 64) : reference, amount, "COP", ret, null);
        SessionService.Result r;
        try { r = sessions.create(m, idem, req); }
        catch (ApiException e) {
            switch (e.code) {
                case "invalid_return_url" -> throw WompiError.input(422, "redirect_url", "URL no permitida para este comercio");
                case "invalid_amount" -> throw WompiError.input(422, "amount_in_cents", "Monto invalido");
                case "idempotency_conflict", "idempotency_in_progress" -> throw dup(m, reference);
                default -> throw WompiError.input(422, "request", "Solicitud invalida");
            }
        }
        if (r.status() != 201) throw dup(m, reference);
        String sid = (String) r.body().get("id");
        String txid = newTxId();
        Map<String, String> d = new LinkedHashMap<>();
        d.put("reference", reference); d.put("email", email); d.put("pm_type", pm.type());
        if (pm.extra() != null) d.put("pm_extra", pm.extra());
        if (redirect != null) d.put("redirect_url", redirect);
        if (pm.simStatus() != null && !pm.simStatus().equals("PENDING")) {
            d.put("sim_status", pm.simStatus()); d.put("sim_at", String.valueOf(System.currentTimeMillis() + SIM_DELAY_MS));
        }
        refs.put(PROFILE, KIND, txid, sid, m.id(), d);
        Events.log("wompi_transaction_created", "merchant_id", m.id(), "session_id", sid, "pm_type", pm.type(), "amount", amount);
        if (d.containsKey("sim_status")) sim.schedule(() -> {
            try { refs.findAny(PROFILE, KIND, txid).ifPresent(ref -> sessions.findAny(ref.sessionId()).ifPresent(s -> settle(ref, s))); }
            catch (RuntimeException e) { Events.log("wompi_sim_error", "type", e.getClass().getSimpleName()); }
        }, SIM_DELAY_MS, TimeUnit.MILLISECONDS);
        var ref = refs.find(PROFILE, KIND, txid, m.id()).orElseThrow();
        return Map.of("data", views.transaction(ref, "CREATED", amount, "COP", ISO_MS.format(Instant.now()),
                (String) r.body().get("checkout_url"), m.name(), true));
    }
    private WompiError dup(Merchant m, String reference) {
        Events.log("wompi_duplicate_reference", "merchant_id", m.id());
        return WompiError.input(422, "reference", "La referencia ya ha sido usada");
    }
    /** Id opaco con la forma del proveedor (NNNNN-NNNNNNNNNN-NNNNN), aleatorio, no secuencial. */
    static String newTxId() {
        return String.format("%05d-%010d-%05d", RNG.nextInt(100000), Math.floorMod(RNG.nextLong(), 10_000_000_000L), RNG.nextInt(100000));
    }

    // ------------------------------------------------------------------ consulta
    /** GET /transactions/{id}. Otro comercio == inexistente (mismo 404). */
    public Map<String, Object> get(WompiAuth.Ctx c, String id) {
        Merchant m = c.merchant();
        var ref = id.length() <= 40 ? refs.find(PROFILE, KIND, id, m.id()) : Optional.<ProviderRefs.Ref>empty();
        if (ref.isEmpty()) {
            boolean other = id.length() <= 40 && refs.findAny(PROFILE, KIND, id).isPresent();
            Events.log("session_not_found", "profile", PROFILE, "scope", other ? "other_merchant" : "unknown", "merchant_id", m.id());
            throw WompiError.notFound();
        }
        var s = sessions.find(ref.get().sessionId(), m.id()).orElseThrow(WompiError::notFound);
        s = settle(ref.get(), s);
        Events.log("wompi_transaction_queried", "merchant_id", m.id(), "session_id", s.id());
        Map<String, Object> v = sessions.view(s);
        return Map.of("data", views.transaction(ref.get(), s.status(), s.amount(), s.currency(), ISO_MS.format(s.createdAt().toInstant()),
                (String) v.get("checkout_url"), m.name(), true), "meta", Map.of());
    }

    /** Resuelve la simulacion pendiente si ya vencio su retardo (idempotente: finalizeSession solo actua sobre sesiones abiertas). */
    SessionRow settle(ProviderRefs.Ref ref, SessionRow s) {
        String st = ref.data().get("sim_status");
        if (st == null || !s.open() || System.currentTimeMillis() < Long.parseLong(ref.data().getOrDefault("sim_at", "0"))) return s;
        switch (st) {
            case "APPROVED" -> { if (sessions.finalizeSession(s, "APPROVED", "payment.approved")) ledger.recordApproval(s.id(), s.merchantId(), s.amount(), s.currency()); }
            case "DECLINED" -> sessions.finalizeSession(s, "DECLINED", "payment.declined");
            default -> sessions.finalizeSession(s, "ERROR", "payment.error");
        }
        Events.log("wompi_sim_resolved", "session_id", s.id(), "result", st);
        return sessions.findAny(s.id()).orElse(s);
    }

    /** Web checkout (GET /p/): abre sesion + transaccion con tarjeta en pagina alojada y devuelve la URL del checkout. */
    public String openCheckout(Merchant m, String reference, long amount, String email, String redirect) {
        Map<String, Object> d = open(m, reference, amount, email == null ? "" : email, redirect, null);
        return null == d ? null : (String) sessionCheckoutUrl(d);
    }
    @SuppressWarnings("unchecked")
    private static Object sessionCheckoutUrl(Map<String, Object> d) {
        Map<String, Object> pm = (Map<String, Object>) ((Map<String, Object>) d.get("data")).get("payment_method");
        return ((Map<String, Object>) pm.get("extra")).get("async_payment_url");
    }
}
