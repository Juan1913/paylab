package com.paylab.core.obs;

import java.util.LinkedHashMap;
import java.util.Map;
import net.logstash.logback.marker.Markers;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Eventos de seguridad/negocio en JSON. NUNCA pasar PAN, CVV, claves ni secretos. */
public final class Events {
    private static final Logger L = LoggerFactory.getLogger("paylab.events");
    private Events() {}
    public static void log(String event, Object... kv) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("event", event);
        for (int i = 0; i + 1 < kv.length; i += 2) m.put(String.valueOf(kv[i]), kv[i + 1]);
        L.info(Markers.appendEntries(m), event);
    }
}
