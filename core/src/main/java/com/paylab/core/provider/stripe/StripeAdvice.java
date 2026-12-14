package com.paylab.core.provider.stripe;

import com.paylab.core.obs.Events;
import com.paylab.core.security.ApiException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

/** Errores con el formato exacto de Stripe. Sin trazas ni detalles internos. */
@RestControllerAdvice(assignableTypes = StripeController.class)
public class StripeAdvice {
    @ExceptionHandler(StripeError.class)
    ResponseEntity<String> stripe(StripeError e) {
        HttpHeaders h = new HttpHeaders(); e.headers.forEach(h::set);
        return StripeController.json(e.status, e.toJson(), h);
    }
    @ExceptionHandler(ApiException.class)
    ResponseEntity<String> api(ApiException e) {
        Events.log("stripe_core_error", "code", e.code);
        return stripe(new StripeError(e.status == 429 ? 429 : 400, "invalid_request_error", null, "The request could not be processed.", null));
    }
    @ExceptionHandler({org.springframework.web.HttpRequestMethodNotSupportedException.class, org.springframework.web.servlet.resource.NoResourceFoundException.class})
    ResponseEntity<String> notFound(Exception e) {
        return stripe(new StripeError(404, "invalid_request_error", null, "Unrecognized request URL. Please see https://stripe.com/docs or we can help at https://support.stripe.com/.", null));
    }
    @ExceptionHandler(Exception.class)
    ResponseEntity<String> other(Exception e) {
        Events.log("unhandled_error", "profile", "stripe", "type", e.getClass().getSimpleName());
        return stripe(new StripeError(500, "api_error", null, "An unknown error occurred.", null));
    }
}
