package com.paylab.core.provider.stripe;

import java.util.Map;

/** Error con el formato de Stripe: {"error":{"type","code","message","param"}}. Nunca lleva trazas ni detalles internos. */
public class StripeError extends RuntimeException {
    public final int status; public final String type, code, param; public final Map<String, String> headers;

    public StripeError(int status, String type, String code, String message, String param, Map<String, String> headers) {
        super(message); this.status = status; this.type = type; this.code = code; this.param = param; this.headers = headers == null ? Map.of() : headers;
    }
    public StripeError(int status, String type, String code, String message, String param) { this(status, type, code, message, param, null); }

    public static StripeError invalid(String message, String param) { return new StripeError(400, "invalid_request_error", null, message, param); }
    public static StripeError invalid(String code, String message, String param) { return new StripeError(400, "invalid_request_error", code, message, param); }
    public static StripeError missing(String param) {
        return new StripeError(400, "invalid_request_error", "parameter_missing", "Missing required param: " + param + ".", param);
    }
    public static StripeError unknownParam(String param) {
        return new StripeError(400, "invalid_request_error", "parameter_unknown", "Received unknown parameter: " + safe(param), safe(param));
    }
    public static StripeError noSuch(String object, String id) {
        return new StripeError(404, "invalid_request_error", "resource_missing", "No such " + object + ": '" + safe(id) + "'", "id");
    }

    /** Sanea un valor del cliente antes de devolverlo en un mensaje (solo caracteres inocuos, longitud acotada). */
    public static String safe(String s) {
        if (s == null) return "";
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < s.length() && sb.length() < 120; i++) {
            char c = s.charAt(i);
            sb.append((c >= 0x21 && c <= 0x7e && c != '"' && c != '\\' && c != '<' && c != '>' && c != '\'') ? c : '?');
        }
        return sb.toString();
    }

    public String toJson() {
        java.util.LinkedHashMap<String, Object> e = new java.util.LinkedHashMap<>();
        if (code != null) e.put("code", code);
        e.put("message", getMessage());
        if (param != null) e.put("param", param);
        e.put("type", type);
        return StripeJson.write(Map.of("error", e));
    }
}
