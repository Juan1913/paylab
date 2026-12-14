package com.paylab.core.provider.placetopay;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.paylab.core.obs.Events;
import java.util.Map;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

/** Errores con el formato de WebCheckout: {"status":{"status":"FAILED","reason":..,"message":..,"date":..}}. Sin detalles internos. */
@RestControllerAdvice(assignableTypes = PtpController.class)
public class PtpAdvice {
    private final ObjectMapper json;
    public PtpAdvice(ObjectMapper om) { json = om.copy().setSerializationInclusion(JsonInclude.Include.ALWAYS); }

    @ExceptionHandler(PtpException.class)
    ResponseEntity<String> ptp(PtpException e) { return body(e.http, e.status); }

    @ExceptionHandler(Exception.class)
    ResponseEntity<String> other(Exception e) {
        Events.log("unhandled_error", "profile", PtpAuth.PROFILE, "type", e.getClass().getSimpleName());
        return body(500, PtpStatus.failed("500", "Internal error"));
    }

    private ResponseEntity<String> body(int http, PtpStatus st) {
        try { return ResponseEntity.status(http).contentType(MediaType.APPLICATION_JSON).body(json.writeValueAsString(Map.of("status", st.toMap()))); }
        catch (JsonProcessingException ex) { return ResponseEntity.status(500).build(); }
    }
}
