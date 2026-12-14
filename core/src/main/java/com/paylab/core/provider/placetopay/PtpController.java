package com.paylab.core.provider.placetopay;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.paylab.core.security.LabRequestFilter;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.util.Map;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** API de WebCheckout (Placetopay/Evertec) tras el prefijo /placetopay. Solo POST con cuerpo JSON que incluye {@code auth}. */
@RestController
@RequestMapping("/placetopay/api")
public class PtpController {
    private final PtpAuth auth; private final PtpService svc; private final ObjectMapper json;
    public PtpController(PtpAuth auth, PtpService svc, ObjectMapper om) {
        this.auth = auth; this.svc = svc;
        this.json = om.copy().setSerializationInclusion(JsonInclude.Include.ALWAYS); // "payment": null, "subscription": null
    }

    @PostMapping("/session")
    ResponseEntity<String> create(HttpServletRequest req) throws IOException {
        var a = auth(req);
        return ok(svc.create(a.merchant(), a.body()));
    }

    @PostMapping("/session/{requestId}")
    ResponseEntity<String> query(@PathVariable String requestId, HttpServletRequest req) throws IOException {
        var a = auth(req);
        return ok(svc.query(a.merchant(), requestId));
    }

    @PostMapping("/session/{requestId}/cancel")
    ResponseEntity<String> cancel(@PathVariable String requestId, HttpServletRequest req) throws IOException {
        var a = auth(req);
        return ok(svc.cancel(a.merchant(), requestId));
    }

    private PtpAuth.Authed auth(HttpServletRequest req) throws IOException {
        // Se lee como maximo MAX_BODY+1 bytes: un cuerpo mayor se rechaza sin cargarlo entero.
        byte[] body = req.getInputStream().readNBytes(PtpAuth.MAX_BODY + 1);
        return auth.authenticate(req.getContentType(), body, LabRequestFilter.clientIp(req));
    }

    private ResponseEntity<String> ok(Map<String, Object> body) {
        try { return ResponseEntity.ok().contentType(MediaType.APPLICATION_JSON).body(json.writeValueAsString(body)); }
        catch (JsonProcessingException e) { throw new IllegalStateException(e); }
    }
}
