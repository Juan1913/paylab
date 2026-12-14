package com.paylab.core.provider.wompi;

import java.util.List;
import java.util.Map;

/** Error con el formato del proveedor: {"error":{"type":...,"reason"|"messages":...}}. Formato exacto de cuerpo: convencion de laboratorio (pagina de errores oficial no legible). */
public class WompiError extends RuntimeException {
    public final int status; public final String type; public final Map<String, List<String>> messages; public final String reason;
    private WompiError(int status, String type, String reason, Map<String, List<String>> messages) {
        super(type); this.status = status; this.type = type; this.reason = reason; this.messages = messages;
    }
    public static WompiError input(int status, String field, String msg) {
        return new WompiError(status, "INPUT_VALIDATION_ERROR", null, Map.of(field, List.of(msg)));
    }
    public static WompiError unauthorized() { return new WompiError(401, "INVALID_ACCESS_TOKEN", "Token de acceso invalido", null); }
    public static WompiError notFound() { return new WompiError(404, "NOT_FOUND_ERROR", "Recurso no encontrado", null); }
    public static WompiError rateLimited() { return new WompiError(429, "RATE_LIMITED", "Demasiadas peticiones", null); }
    public Map<String, Object> body() {
        Map<String, Object> e = new java.util.LinkedHashMap<>();
        e.put("type", type);
        if (reason != null) e.put("reason", reason);
        if (messages != null) e.put("messages", messages);
        return Map.of("error", e);
    }
}
