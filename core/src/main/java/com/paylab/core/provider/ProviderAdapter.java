package com.paylab.core.provider;

import com.paylab.core.merchant.Merchant;
import com.paylab.core.session.SessionRow;
import java.util.Map;

/**
 * Perfil de proveedor. Un adaptador traduce entre el modelo canonico del nucleo y el contrato de una pasarela concreta.
 *
 * <p>Un adaptador es un {@code @Component}. Define:
 * <ul>
 *   <li>sus propios controladores REST bajo el prefijo {@code /<profile>/...} (el borde enruta esos prefijos);</li>
 *   <li>la autenticacion propia de su API (no usa el filtro {@code /v1}); use {@code MerchantRepo.findByLookup};</li>
 *   <li>el aprovisionamiento de comercios de laboratorio desde variables de entorno ({@link #provision});</li>
 *   <li>el formato y la firma de sus notificaciones ({@link #buildNotification}) y su politica de reintentos;</li>
 *   <li>como se devuelve al cliente al comercio ({@link #redirectAfter}).</li>
 * </ul>
 * Reutiliza {@code SessionService} (crear/consultar/cancelar sesiones canonicas) y la pagina de pago alojada.
 * No registres PAN, CVV, claves ni secretos. Todo dato es de laboratorio.
 */
public interface ProviderAdapter {
    long[] DEFAULT_BACKOFF_SECONDS = {60, 300, 1800, 7200, 43200};

    String profile();

    /** Crea o actualiza los comercios de este perfil leyendo el entorno. Se invoca al arrancar. */
    default void provision(MerchantProvisioner p) {}

    /**
     * Arma la peticion de notificacion para un intento. Se invoca en CADA intento (la firma puede incluir una marca de tiempo fresca).
     * Devuelve {@code null} si el perfil no envia notificaciones para este evento (p. ej. Transbank: el comercio consulta/confirma).
     * @param cfg credenciales del perfil descifradas; siempre incluye {@code webhook_secret} si se aprovisiono uno.
     */
    Notification buildNotification(Merchant m, Map<String, String> cfg, NotificationEvent ev, int attempt);

    /** Esperas entre reintentos tras el primer intento. Vacio = un solo intento sin reintentos. */
    default long[] retryBackoffSeconds() { return DEFAULT_BACKOFF_SECONDS; }

    /** Segundos que se espera la respuesta del comercio al entregar (el proveedor real define el suyo; p. ej. Mercado Pago 22). */
    default int deliveryTimeoutSeconds() { return 5; }

    /** Si el codigo HTTP del comercio cuenta como entregado. */
    default boolean delivered(int httpStatus) { return (httpStatus >= 200 && httpStatus < 300) || httpStatus == 409; }

    /** Redireccion del cliente al comercio tras un estado final. Por defecto: return_url con session_id y status (informativos). */
    default Redirect redirectAfter(Merchant m, SessionRow s, Map<String, Object> sessionView) {
        return Redirect.get(s.returnUrl(), new java.util.LinkedHashMap<>(Map.of("session_id", s.id(), "status", s.status())));
    }
}
