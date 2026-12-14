package com.paylab.core.security;

import java.util.Map;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.servlet.resource.NoResourceFoundException;

@RestControllerAdvice(basePackages = "com.paylab.core.session")
public class ApiAdvice {
    static Map<String, Object> err(String code, String msg) { return Map.of("error", Map.of("code", code, "message", msg)); }
    @ExceptionHandler(ApiException.class)
    ResponseEntity<?> api(ApiException e) { return ResponseEntity.status(e.status).body(err(e.code, e.getMessage())); }
    @ExceptionHandler(HttpMessageNotReadableException.class)
    ResponseEntity<?> bad(HttpMessageNotReadableException e) { return ResponseEntity.status(422).body(err("invalid_json", "cuerpo invalido")); }
    @ExceptionHandler(NoResourceFoundException.class)
    ResponseEntity<?> nf(NoResourceFoundException e) { return ResponseEntity.status(404).body(err("not_found", "no encontrado")); }
    @ExceptionHandler(Exception.class)
    ResponseEntity<?> other(Exception e) {
        com.paylab.core.obs.Events.log("unhandled_error", "type", e.getClass().getSimpleName());
        return ResponseEntity.status(500).body(err("internal_error", "error interno"));
    }
}
