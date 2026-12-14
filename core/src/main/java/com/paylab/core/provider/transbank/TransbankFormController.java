package com.paylab.core.provider.transbank;

import com.paylab.core.config.Props;
import com.paylab.core.obs.Events;
import com.paylab.core.security.LabRequestFilter;
import com.paylab.core.security.RateLimiter;
import jakarta.servlet.http.HttpServletRequest;
import java.net.URI;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

/**
 * Equivalente laboratorio de https://webpay3gint.transbank.cl/webpayserver/initTransaction [DOC]: el comercio redirige al navegador
 * con un formulario POST que lleva el input token_ws. Aqui se valida el token (5 min) y se pasa a la pagina de pago alojada generica.
 * Solo POST: no se acepta el token por GET/query (quedaria en historiales, logs y Referer).
 */
@RestController
@RequestMapping("/transbank/webpayserver")
public class TransbankFormController {
    private final TransbankService svc; private final RateLimiter limiter; private final Props props;
    public TransbankFormController(TransbankService svc, RateLimiter limiter, Props props) { this.svc = svc; this.limiter = limiter; this.props = props; }

    @PostMapping(value = "/initTransaction", consumes = MediaType.APPLICATION_FORM_URLENCODED_VALUE)
    ResponseEntity<String> init(HttpServletRequest req, @RequestParam(name = "token_ws", required = false) String tokenWs) {
        String ip = LabRequestFilter.clientIp(req);
        if (!limiter.allow("tbk:form:" + ip, Math.max(props.checkoutPerMin(), 1), 60_000)) {
            Events.log("rate_limited", "scope", "transbank_form", "profile", TbkRules.PROFILE);
            return page(HttpStatus.TOO_MANY_REQUESTS, "Demasiados intentos. Espera un momento.");
        }
        try {
            String url = svc.openForm(tokenWs);
            return ResponseEntity.status(HttpStatus.SEE_OTHER).location(URI.create(url)).header(HttpHeaders.CACHE_CONTROL, "no-store").build();
        } catch (TbkException e) {
            return page(HttpStatus.BAD_REQUEST, "Transaccion no disponible.");
        }
    }
    private static ResponseEntity<String> page(HttpStatus st, String msg) {
        return ResponseEntity.status(st).contentType(MediaType.TEXT_HTML)
                .body("<!DOCTYPE html><html><head><meta charset=\"utf-8\"><title>Pago</title></head><body><p>" + msg + "</p></body></html>");
    }
}
