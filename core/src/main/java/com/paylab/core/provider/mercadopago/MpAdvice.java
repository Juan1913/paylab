package com.paylab.core.provider.mercadopago;

import com.paylab.core.obs.Events;
import com.paylab.core.security.ApiException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

/** Errores con la forma de Mercado Pago, sin trazas ni detalles internos. */
@RestControllerAdvice(assignableTypes = MercadoPagoController.class)
class MpAdvice {
    static Map<String, Object> body(int status, String error, String message, Integer code) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("message", message); m.put("error", error); m.put("status", status);
        m.put("cause", code == null ? List.of() : List.of(Map.of("code", code, "description", message)));
        return m;
    }
    private static ResponseEntity<Object> json(int status, Object b) { return ResponseEntity.status(status).contentType(MediaType.APPLICATION_JSON).body(b); }

    @ExceptionHandler(MpException.class)
    ResponseEntity<Object> mp(MpException e) { return json(e.status, body(e.status, e.error, e.getMessage(), e.causeCode)); }

    /** Errores del nucleo (validaciones de SessionService) traducidos al formato MP. */
    @ExceptionHandler(ApiException.class)
    ResponseEntity<Object> api(ApiException e) {
        if (e.status == 429) return json(429, body(429, "too_many_requests", "Too many requests", null));
        if (e.status == 409) return json(400, body(400, "bad_request", "Invalid action for the payment status", 3000));
        return json(400, body(400, "bad_request", e.getMessage(), 1));
    }
    @ExceptionHandler(Exception.class)
    ResponseEntity<Object> other(Exception e) {
        Events.log("unhandled_error", "profile", "mercadopago", "type", e.getClass().getSimpleName());
        return json(500, body(500, "internal_error", "Internal server error", null));
    }
}
