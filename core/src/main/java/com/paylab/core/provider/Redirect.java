package com.paylab.core.provider;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.Map;

/** Como se devuelve al cliente al comercio. method = GET (redireccion con query) o POST (formulario). */
public record Redirect(String method, String url, Map<String, String> params) {
    public static Redirect get(String url, Map<String, String> params) { return new Redirect("GET", url, params); }
    public static Redirect post(String url, Map<String, String> params) { return new Redirect("POST", url, params); }
    public boolean isPost() { return "POST".equals(method); }
    public String toUrl() {
        if (params == null || params.isEmpty()) return url;
        StringBuilder sb = new StringBuilder(url).append(url.contains("?") ? '&' : '?');
        boolean first = true;
        for (var e : params.entrySet()) {
            if (!first) sb.append('&'); first = false;
            sb.append(URLEncoder.encode(e.getKey(), StandardCharsets.UTF_8)).append('=')
              .append(URLEncoder.encode(e.getValue(), StandardCharsets.UTF_8));
        }
        return sb.toString();
    }
}
