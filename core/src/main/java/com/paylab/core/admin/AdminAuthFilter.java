package com.paylab.core.admin;

import com.paylab.core.config.Props;
import com.paylab.core.obs.Events;
import com.paylab.core.util.Crypto;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/** /admin/** (vistas de solo lectura y ajuste de limites en AdminLimitsController), solo alcanzable desde la red de gestion (el borde no lo enruta) y exige X-Admin-Token. */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 11)
public class AdminAuthFilter extends OncePerRequestFilter {
    private final Props props;
    public AdminAuthFilter(Props p) { props = p; }
    @Override protected boolean shouldNotFilter(HttpServletRequest r) { return !r.getRequestURI().startsWith("/admin/"); }
    @Override
    protected void doFilterInternal(HttpServletRequest req, HttpServletResponse res, FilterChain chain) throws ServletException, IOException {
        String tok = props.adminToken();
        if (tok == null || tok.length() < 24 || !Crypto.ctEquals(tok, req.getHeader("X-Admin-Token"))) {
            Events.log("admin_auth_failed", "path", req.getRequestURI());
            res.setStatus(403); res.setContentType("application/json");
            res.getWriter().write("{\"error\":{\"code\":\"forbidden\",\"message\":\"acceso denegado\"}}"); return;
        }
        chain.doFilter(req, res);
    }
}
