package com.paylab.core.config;

import java.util.concurrent.atomic.AtomicInteger;

/**
 * Limites de tasa ajustables en caliente por el administrador (panel). 0 = sin ajuste: vale el valor del entorno.
 * Es estado en memoria de un nodo: se pierde al reiniciar, y entonces vuelven los valores de PAYLAB_*.
 * Lo leen los accesos de {@link Props}, asi que todos los perfiles lo respetan sin cambios.
 */
public final class RuntimeLimits {
    public static final int MAX = 1_000_000;
    private static final AtomicInteger API = new AtomicInteger(0);
    private static final AtomicInteger CHECKOUT = new AtomicInteger(0);
    private RuntimeLimits() {}

    public static int apiOverride() { return API.get(); }
    public static int checkoutOverride() { return CHECKOUT.get(); }
    public static void setApi(int v) { API.set(check(v)); }
    public static void setCheckout(int v) { CHECKOUT.set(check(v)); }
    public static void reset() { API.set(0); CHECKOUT.set(0); }

    private static int check(int v) {
        if (v < 0 || v > MAX) throw new IllegalArgumentException("fuera de rango (0 a " + MAX + ")");
        return v;
    }
}
