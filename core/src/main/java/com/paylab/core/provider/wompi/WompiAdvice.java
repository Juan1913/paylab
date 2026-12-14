package com.paylab.core.provider.wompi;

import com.paylab.core.obs.Events;
import com.paylab.core.security.ApiException;
import java.util.Map;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.servlet.resource.NoResourceFoundException;

/** Errores en el formato del proveedor, sin trazas ni detalles internos. */
@RestControllerAdvice(basePackages = "com.paylab.core.provider.wompi")
public class WompiAdvice {
    @ExceptionHandler(WompiError.class)
    ResponseEntity<?> wompi(WompiError e) { return ResponseEntity.status(e.status).body(e.body()); }
    @ExceptionHandler(HttpMessageNotReadableException.class)
    ResponseEntity<?> bad(HttpMessageNotReadableException e) { return ResponseEntity.status(422).body(WompiError.input(422, "body", "Cuerpo JSON invalido").body()); }
    @ExceptionHandler({NoResourceFoundException.class, org.springframework.web.HttpRequestMethodNotSupportedException.class})
    ResponseEntity<?> nf(Exception e) { return ResponseEntity.status(404).body(WompiError.notFound().body()); }
    @ExceptionHandler(ApiException.class)
    ResponseEntity<?> api(ApiException e) { return ResponseEntity.status(e.status == 429 ? 429 : 422).body(WompiError.input(422, "request", "Solicitud invalida").body()); }
    @ExceptionHandler(Exception.class)
    ResponseEntity<?> other(Exception e) {
        Events.log("unhandled_error", "profile", "wompi", "type", e.getClass().getSimpleName());
        return ResponseEntity.status(500).body(Map.of("error", Map.of("type", "INTERNAL_ERROR", "reason", "Error interno")));
    }
}
