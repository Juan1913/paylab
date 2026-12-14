package com.paylab.core.provider.paypal;

import com.paylab.core.obs.Events;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.HttpMediaTypeNotSupportedException;
import org.springframework.web.HttpRequestMethodNotSupportedException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

/** Errores de la API del perfil paypal, con el formato del proveedor. */
@RestControllerAdvice(basePackages = "com.paylab.core.provider.paypal")
public class PaypalAdvice {
    private static final SecureRandom RNG = new SecureRandom();

    static String debugId() { byte[] b = new byte[7]; RNG.nextBytes(b); return HexFormat.of().formatHex(b).substring(0, 13); }

    public static ResponseEntity<Map<String, Object>> render(PaypalException e) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("name", e.name); m.put("message", e.getMessage()); m.put("debug_id", debugId());
        if (!e.details.isEmpty()) m.put("details", e.details);
        m.put("links", List.of(Map.of("href", "https://developer.paypal.com/api/rest/reference/orders/v2/errors/#" + e.name.toLowerCase(),
                "rel", "information_link", "method", "GET")));
        HttpHeaders h = new HttpHeaders();
        h.setContentType(MediaType.APPLICATION_JSON);
        if (e.status == 429) h.set("Retry-After", "30");
        if (e.status == 401) h.set("WWW-Authenticate", "Bearer realm=\"paypal-lab\"");
        return new ResponseEntity<>(m, h, e.status);
    }

    @ExceptionHandler(PaypalException.class)
    ResponseEntity<Map<String, Object>> pp(PaypalException e) { return render(e); }

    @ExceptionHandler({HttpMessageNotReadableException.class, MissingServletRequestParameterException.class})
    ResponseEntity<Map<String, Object>> bad(Exception e) {
        return render(PaypalException.invalid(null, "MALFORMED_REQUEST_JSON", "The request JSON is not well formed."));
    }
    @ExceptionHandler(HttpMediaTypeNotSupportedException.class)
    ResponseEntity<Map<String, Object>> media(Exception e) {
        return render(new PaypalException(415, "UNSUPPORTED_MEDIA_TYPE", "The server does not support the request payload's media type.")
                .detail(null, "UNSUPPORTED_MEDIA_TYPE", "Content-Type is not supported."));
    }
    @ExceptionHandler(HttpRequestMethodNotSupportedException.class)
    ResponseEntity<Map<String, Object>> method(Exception e) {
        return render(new PaypalException(405, "METHOD_NOT_ALLOWED", "The server does not implement the requested method."));
    }
    @ExceptionHandler(Exception.class)
    ResponseEntity<Map<String, Object>> other(Exception e) {
        Events.log("unhandled_error", "profile", "paypal", "type", e.getClass().getSimpleName());
        return render(PaypalException.internal());
    }
}
