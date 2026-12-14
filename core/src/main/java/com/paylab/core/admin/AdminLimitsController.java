package com.paylab.core.admin;

import com.paylab.core.config.Props;
import com.paylab.core.config.RuntimeLimits;
import com.paylab.core.obs.Events;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

/**
 * Ajuste en caliente de los limites de tasa. Va aparte de AdminController (que es solo lectura) y queda
 * detras de AdminAuthFilter (X-Admin-Token, solo red interna; el borde no enruta /admin).
 */
@RestController
@RequestMapping("/admin/limits")
public class AdminLimitsController {
    private final Props props;
    public AdminLimitsController(Props props) { this.props = props; }

    @GetMapping
    Map<String, Object> get() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("api_per_min", props.apiPerMin());
        m.put("checkout_per_min", props.checkoutPerMin());
        m.put("api_per_min_default", props.apiPerMinEnv());
        m.put("checkout_per_min_default", props.checkoutPerMinEnv());
        m.put("overridden", RuntimeLimits.apiOverride() > 0 || RuntimeLimits.checkoutOverride() > 0);
        return m;
    }

    public record Req(Integer api_per_min, Integer checkout_per_min) {}

    @PutMapping
    Map<String, Object> put(@RequestBody Req r) {
        if (r == null || (r.api_per_min() == null && r.checkout_per_min() == null))
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "indica api_per_min y/o checkout_per_min");
        try {
            if (r.api_per_min() != null) { if (r.api_per_min() < 1) throw new IllegalArgumentException("api_per_min >= 1"); RuntimeLimits.setApi(r.api_per_min()); }
            if (r.checkout_per_min() != null) { if (r.checkout_per_min() < 1) throw new IllegalArgumentException("checkout_per_min >= 1"); RuntimeLimits.setCheckout(r.checkout_per_min()); }
        } catch (IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, e.getMessage());
        }
        Events.log("limits_changed", "api_per_min", props.apiPerMin(), "checkout_per_min", props.checkoutPerMin());
        return get();
    }

    @DeleteMapping
    Map<String, Object> reset() {
        RuntimeLimits.reset();
        Events.log("limits_changed", "api_per_min", props.apiPerMin(), "checkout_per_min", props.checkoutPerMin(), "reset", true);
        return get();
    }
}
