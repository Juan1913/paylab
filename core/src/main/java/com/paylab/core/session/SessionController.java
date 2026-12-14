package com.paylab.core.session;

import com.paylab.core.merchant.Merchant;
import com.paylab.core.obs.Events;
import com.paylab.core.security.ApiException;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Map;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/v1/sessions")
public class SessionController {
    private final SessionService sessions;
    public SessionController(SessionService s) { sessions = s; }
    private static Merchant mer(HttpServletRequest r) { return (Merchant) r.getAttribute("merchant"); }

    @PostMapping
    ResponseEntity<Map<String, Object>> create(HttpServletRequest req, @RequestHeader(value = "Idempotency-Key", required = false) String key,
                                               @RequestBody SessionService.CreateReq body) {
        var r = sessions.create(mer(req), key, body);
        return ResponseEntity.status(r.status()).body(r.body());
    }
    @GetMapping("/{id}")
    Map<String, Object> get(HttpServletRequest req, @PathVariable String id) {
        // Propiedad verificada en la consulta (merchant_id): una sesion ajena responde igual que una inexistente.
        var s = sessions.find(id, mer(req).id());
        if (s.isEmpty()) {
            Events.log("session_not_found", "session_id", id, "scope", sessions.findAny(id).isPresent() ? "other_merchant" : "unknown");
            throw new ApiException(404, "not_found", "sesion no encontrada");
        }
        return sessions.view(s.get());
    }
    @PostMapping("/{id}/cancel")
    Map<String, Object> cancel(HttpServletRequest req, @PathVariable String id) {
        return sessions.cancel(id, mer(req)).orElseThrow(() -> new ApiException(404, "not_found", "sesion no encontrada"));
    }
}
