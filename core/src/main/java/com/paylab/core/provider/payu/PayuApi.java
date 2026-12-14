package com.paylab.core.provider.payu;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.paylab.core.config.Props;
import com.paylab.core.obs.Events;
import com.paylab.core.security.LabRequestFilter;
import com.paylab.core.security.RateLimiter;
import jakarta.servlet.http.HttpServletRequest;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Component;

/**
 * Soporte comun de las APIs JSON de PayU (Payments y Reports 4.0): analisis del cuerpo, autenticacion {@code merchant.apiLogin/apiKey},
 * limites y respuestas con el formato PayU ({@code code}: SUCCESS|ERROR, {@code error}, ...).
 * Se usa un ObjectMapper propio: PayU devuelve {@code "error":null} explicito y el de Spring omite los nulos.
 * NUNCA se registra el cuerpo ni se reflejan trozos de el en los errores (puede contener PAN/CVV).
 */
@Component
public class PayuApi {
    /** Error de negocio PayU: HTTP 200 con code=ERROR (decision de lab: la doc no define HTTP status de error). */
    public static class Fail extends RuntimeException {
        public final int http;
        public Fail(int http, String msg) { super(msg); this.http = http; }
        public Fail(String msg) { this(200, msg); }
    }
    public record Req(JsonNode root, String command, PayuMerchants.Cred cred, boolean test, String ip) {}
    static final ObjectMapper OM = new ObjectMapper();
    static final int MAX_BODY = 64 * 1024;

    private final PayuMerchants merchants; private final RateLimiter limiter; private final Props props;
    public PayuApi(PayuMerchants m, RateLimiter l, Props p) { merchants = m; limiter = l; props = p; }

    public Req authenticate(byte[] body, HttpServletRequest http, String api) {
        String ip = LabRequestFilter.clientIp(http);
        if (!limiter.allow("payu-api:ip:" + ip, Math.max(300, props.apiPerMin() * 2), 60_000)) { Events.log("rate_limited", "scope", "payu_" + api + "_ip", "profile", "payu"); throw new Fail(429, "Too many requests"); }
        if (body == null || body.length == 0 || body.length > MAX_BODY) throw new Fail(400, "Invalid request");
        JsonNode root;
        try { root = OM.readTree(body); } catch (java.io.IOException e) { throw new Fail(400, "Invalid request"); }
        if (root == null || !root.isObject()) throw new Fail(400, "Invalid request");
        JsonNode mer = root.get("merchant");
        String login = text(mer == null ? null : mer.get("apiLogin")), key = text(mer == null ? null : mer.get("apiKey"));
        var cred = merchants.authenticate(login, key);
        if (cred.isEmpty()) {
            Events.log("auth_failed", "profile", "payu", "scope", api);
            if (!limiter.allow("payu-api:authfail:" + ip, 10, 60_000)) { Events.log("rate_limited", "scope", "payu_" + api + "_auth_failures", "profile", "payu"); throw new Fail(429, "Too many requests"); }
            throw new Fail("Invalid credentials");
        }
        var c = cred.get();
        org.slf4j.MDC.put("merchant_id", c.m().id());
        if (!limiter.allow("payu-api:m:" + c.m().id(), props.apiPerMin(), 60_000)) {
            Events.log("rate_limited", "scope", "payu_" + api + "_merchant", "profile", "payu", "merchant_id", c.m().id()); throw new Fail(429, "Too many requests"); }
        String command = text(root.get("command"));
        if (command == null || !command.matches("[A-Z_]{1,40}")) throw new Fail("Invalid command");
        JsonNode t = root.get("test");
        boolean test = t == null || t.isNull() || t.asBoolean(true);
        Events.log("auth_ok", "profile", "payu", "scope", api, "command", command);
        return new Req(root, command, c, test, ip);
    }

    public static String text(JsonNode n) { return n != null && n.isTextual() ? n.asText() : null; }

    public static ResponseEntity<String> json(int http, Object body) {
        try { return ResponseEntity.status(http).contentType(MediaType.APPLICATION_JSON).body(OM.writeValueAsString(body)); }
        catch (JsonProcessingException e) { throw new IllegalStateException(e); }
    }
    public static Map<String, Object> m(Object... kv) {
        Map<String, Object> o = new LinkedHashMap<>();
        for (int i = 0; i + 1 < kv.length; i += 2) o.put((String) kv[i], kv[i + 1]);
        return o;
    }
}
