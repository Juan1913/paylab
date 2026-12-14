package com.paylab.core.provider.paypal;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Error con el formato REST de PayPal: {name, message, debug_id, details[], links[]}. Nunca lleva trazas ni detalles internos. */
public class PaypalException extends RuntimeException {
    public final int status; public final String name; public final List<Map<String, String>> details = new ArrayList<>();

    public PaypalException(int status, String name, String message) { super(message); this.status = status; this.name = name; }

    public PaypalException detail(String field, String issue, String description) {
        Map<String, String> d = new LinkedHashMap<>();
        if (field != null) { d.put("field", field); d.put("location", "body"); }
        d.put("issue", issue); d.put("description", description);
        details.add(d); return this;
    }
    public PaypalException headerDetail(String field, String issue, String description) {
        Map<String, String> d = new LinkedHashMap<>();
        d.put("field", field); d.put("location", "header"); d.put("issue", issue); d.put("description", description);
        details.add(d); return this;
    }

    public static final String INVALID_REQUEST_MSG = "Request is not well-formed, syntactically incorrect, or violates schema.";
    public static final String UNPROCESSABLE_MSG = "The requested action could not be performed, semantically incorrect, or failed business validation.";
    public static final String NOT_FOUND_MSG = "The specified resource does not exist.";

    public static PaypalException invalid(String field, String issue, String desc) {
        return new PaypalException(400, "INVALID_REQUEST", INVALID_REQUEST_MSG).detail(field, issue, desc);
    }
    public static PaypalException unprocessable(String issue, String desc) {
        return new PaypalException(422, "UNPROCESSABLE_ENTITY", UNPROCESSABLE_MSG).detail(null, issue, desc);
    }
    public static PaypalException unprocessable(String field, String issue, String desc) {
        return new PaypalException(422, "UNPROCESSABLE_ENTITY", UNPROCESSABLE_MSG).detail(field, issue, desc);
    }
    /** Misma forma para "no existe" y "es de otro comercio" (aislamiento). */
    public static PaypalException notFound() {
        return new PaypalException(404, "RESOURCE_NOT_FOUND", NOT_FOUND_MSG)
                .detail(null, "INVALID_RESOURCE_ID", "Specified resource ID does not exist. Please check the resource ID and try again.");
    }
    public static PaypalException authFailure() {
        return new PaypalException(401, "AUTHENTICATION_FAILURE", "Authentication failed due to invalid authentication credentials or a missing Authorization header.");
    }
    public static PaypalException rateLimited() {
        return new PaypalException(429, "RATE_LIMIT_REACHED", "Too many requests. Blocked due to rate limitation.");
    }
    public static PaypalException internal() {
        return new PaypalException(500, "INTERNAL_SERVER_ERROR", "An internal server error has occurred.");
    }
}
