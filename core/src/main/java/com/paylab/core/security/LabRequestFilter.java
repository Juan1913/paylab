package com.paylab.core.security;

import com.paylab.core.config.Props;
import com.paylab.core.obs.Events;
import com.paylab.core.util.Crypto;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import org.slf4j.MDC;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/** Contexto de peticion (trace_id, src_ip), cabeceras de seguridad y access log sin query string (lleva tokens). */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
public class LabRequestFilter extends OncePerRequestFilter {
    private final Props props;
    public LabRequestFilter(Props props) { this.props = props; }

    public static String clientIp(HttpServletRequest r) { return (String) r.getAttribute("clientIp"); }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest r) { return r.getServerPort() == 8081; }

    @Override
    protected void doFilterInternal(HttpServletRequest req, HttpServletResponse res, FilterChain chain)
            throws ServletException, IOException {
        long t0 = System.nanoTime();
        String hdr = req.getHeader(props.clientIpHeader());
        String ip = (hdr != null && hdr.matches("[0-9a-fA-F:.]{3,45}")) ? hdr : req.getRemoteAddr();
        String trace = Crypto.id("req_");
        req.setAttribute("clientIp", ip);
        MDC.put("trace_id", trace); MDC.put("src_ip", ip);
        res.setHeader("X-Request-Id", trace);
        res.setHeader("X-Content-Type-Options", "nosniff");
        res.setHeader("Referrer-Policy", "no-referrer");
        res.setHeader("Cache-Control", "no-store");
        res.setHeader("X-Frame-Options", "DENY");
        res.setHeader("Content-Security-Policy",
                "default-src 'none'; style-src 'unsafe-inline'; frame-ancestors 'none'; base-uri 'none'");
        try { chain.doFilter(req, res); }
        finally {
            Events.log("http_request", "method", req.getMethod(), "path", maskTokens(req.getRequestURI()),
                    "status", res.getStatus(), "ms", (System.nanoTime() - t0) / 1_000_000,
                    "ua", trunc(req.getHeader("User-Agent")));
            MDC.clear();
        }
    }
    /** Los tokens de un solo uso que viajan en la ruta (p. ej. Transbank, 64 hex) no deben quedar en los logs. */
    public static String maskTokens(String path) { return path == null ? null : path.replaceAll("[0-9a-fA-F]{64}", "<token>"); }
    private static String trunc(String s) { return s == null ? null : s.substring(0, Math.min(s.length(), 120)); }
}
