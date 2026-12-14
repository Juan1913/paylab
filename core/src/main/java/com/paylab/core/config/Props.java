package com.paylab.core.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "paylab")
public record Props(String vaultKey, String checkoutSecret, String publicBaseUrl, String acquirerUrl,
                    int sessionTtlMinutes, String clientIpHeader, int apiPerMin, int checkoutPerMin,
                    int maxAttempts, int ipAttempts5m, int ipDistinctCards10m, int cardDeclines10m, String adminToken) {
    /** Peticiones de API por minuto y comercio: el ajuste del administrador (si existe) manda sobre el entorno. */
    @Override public int apiPerMin() { int o = RuntimeLimits.apiOverride(); return o > 0 ? o : apiPerMin; }
    /** Intentos de pago por minuto y IP en el checkout. */
    @Override public int checkoutPerMin() { int o = RuntimeLimits.checkoutOverride(); return o > 0 ? o : checkoutPerMin; }
    /** Valores del entorno, sin el ajuste en caliente. */
    public int apiPerMinEnv() { return apiPerMin; }
    public int checkoutPerMinEnv() { return checkoutPerMin; }
}
