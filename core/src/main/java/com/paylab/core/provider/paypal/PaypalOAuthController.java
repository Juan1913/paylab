package com.paylab.core.provider.paypal;

import jakarta.servlet.http.HttpServletRequest;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

@RestController
public class PaypalOAuthController {
    private final PaypalAuth auth;
    public PaypalOAuthController(PaypalAuth a) { auth = a; }

    @PostMapping(value = "/paypal/v1/oauth2/token", consumes = MediaType.APPLICATION_FORM_URLENCODED_VALUE)
    ResponseEntity<Map<String, Object>> token(HttpServletRequest req, @RequestParam(value = "grant_type", required = false) String grantType) {
        return ResponseEntity.ok().contentType(MediaType.APPLICATION_JSON).body(auth.issue(req, grantType));
    }

    @ExceptionHandler(PaypalAuth.OAuthError.class)
    ResponseEntity<Map<String, Object>> oauthError(PaypalAuth.OAuthError e) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("error", e.error); m.put("error_description", e.getMessage());
        return ResponseEntity.status(e.status).contentType(MediaType.APPLICATION_JSON).body(m);
    }
}
