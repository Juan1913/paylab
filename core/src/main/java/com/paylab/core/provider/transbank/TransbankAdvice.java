package com.paylab.core.provider.transbank;

import com.paylab.core.obs.Events;
import java.util.Map;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.HttpMediaTypeNotAcceptableException;
import org.springframework.web.HttpMediaTypeNotSupportedException;
import org.springframework.web.HttpRequestMethodNotSupportedException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.servlet.resource.NoResourceFoundException;

/** Errores con el formato Transbank: {"error_message": "..."} (400, 401, 404, 405, 406, 415, 422, 429, 500). Sin trazas. */
@RestControllerAdvice(basePackageClasses = TransbankAdvice.class)
public class TransbankAdvice {
    private static ResponseEntity<Map<String, String>> out(int st, String msg) {
        return ResponseEntity.status(st).contentType(MediaType.APPLICATION_JSON).body(Map.of("error_message", msg));
    }
    @ExceptionHandler(TbkException.class) ResponseEntity<?> tbk(TbkException e) { return out(e.status, e.getMessage()); }
    @ExceptionHandler(HttpRequestMethodNotSupportedException.class) ResponseEntity<?> m405(Exception e) { return out(405, "Method Not Allowed"); }
    @ExceptionHandler(HttpMediaTypeNotSupportedException.class) ResponseEntity<?> m415(Exception e) { return out(415, "Unsupported Media Type"); }
    @ExceptionHandler(HttpMediaTypeNotAcceptableException.class) ResponseEntity<?> m406(Exception e) { return out(406, "Not Acceptable"); }
    @ExceptionHandler(NoResourceFoundException.class) ResponseEntity<?> m404(Exception e) { return out(404, "Not Found"); }
    @ExceptionHandler(Exception.class) ResponseEntity<?> other(Exception e) {
        Events.log("unhandled_error", "profile", TbkRules.PROFILE, "type", e.getClass().getSimpleName());
        return out(500, "Internal Server Error");
    }
}
