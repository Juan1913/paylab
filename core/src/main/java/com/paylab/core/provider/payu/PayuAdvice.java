package com.paylab.core.provider.payu;

import java.util.Map;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.HttpMediaTypeNotSupportedException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

/** Errores del perfil PayU: formato PayU, sin trazas ni detalles internos, sin reflejar el cuerpo recibido. */
@RestControllerAdvice(basePackages = "com.paylab.core.provider.payu")
public class PayuAdvice {
    private static ResponseEntity<String> err(int http, String msg) {
        Map<String, Object> b = PayuApi.m("code", "ERROR", "error", msg, "transactionResponse", null);
        return PayuApi.json(http, b);
    }
    @ExceptionHandler(HttpMessageNotReadableException.class) ResponseEntity<String> bad(HttpMessageNotReadableException e) { return err(400, "Invalid request"); }
    @ExceptionHandler(HttpMediaTypeNotSupportedException.class) ResponseEntity<String> mt(HttpMediaTypeNotSupportedException e) { return err(415, "Unsupported content type"); }
    @ExceptionHandler(org.springframework.web.HttpRequestMethodNotSupportedException.class) ResponseEntity<String> ms(Exception e) { return err(405, "Method not allowed"); }
    @ExceptionHandler(org.springframework.web.servlet.resource.NoResourceFoundException.class) ResponseEntity<String> nf(Exception e) { return err(404, "Not found"); }
    @ExceptionHandler(Exception.class)
    ResponseEntity<String> other(Exception e) {
        com.paylab.core.obs.Events.log("unhandled_error", "type", e.getClass().getSimpleName(), "profile", "payu");
        return err(500, "Internal error");
    }
}
