package com.paylab.core.webhook;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.paylab.core.merchant.MerchantRepo;
import com.paylab.core.obs.Events;
import com.paylab.core.provider.Notification;
import com.paylab.core.provider.NotificationEvent;
import com.paylab.core.provider.ProviderRegistry;
import com.paylab.core.util.Crypto;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.slf4j.MDC;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.client.RestClient;

/**
 * Entrega de notificaciones. El formato, la firma, los reintentos y el criterio de "entregado" los define el perfil
 * del comercio (ProviderAdapter). La URL de destino es SIEMPRE la registrada del comercio (nunca la de la peticion: evita SSRF).
 */
@Service
public class WebhookService {
    private final JdbcClient db; private final MerchantRepo merchants;
    private final java.util.concurrent.ConcurrentHashMap<Integer, RestClient> clients = new java.util.concurrent.ConcurrentHashMap<>();
    private final ObjectMapper om; private final ProviderRegistry registry;
    public WebhookService(JdbcClient db, MerchantRepo m, ObjectMapper om, ProviderRegistry r) {
        this.db = db; merchants = m; this.om = om; registry = r;
    }

    /** Encola un evento con la instantanea canonica de la sesion; el perfil la traduce al entregar. */
    public void enqueue(String merchantId, String type, String sessionId, Map<String, Object> sessionView) {
        String id = Crypto.id("evt_");
        String profile = merchants.find(merchantId).map(m -> m.profile()).orElse("generic");
        try {
            String payload = om.writeValueAsString(Map.of("type", type, "created", Instant.now().getEpochSecond(), "session", sessionView));
            db.sql("INSERT INTO webhook_events(id,merchant_id,session_id,type,payload,profile) VALUES(?,?,?,?,?,?)")
              .params(id, merchantId, sessionId, type, payload, profile).update();
            Events.log("webhook_enqueued", "event_id", id, "type", type, "session_id", sessionId, "merchant_id", merchantId, "profile", profile);
        } catch (Exception e) { throw new IllegalStateException(e); }
    }

    record Due(String id, String merchantId, String sessionId, String type, String payload, int attempts) {}

    /** Eventos que se reclaman por ciclo y entregas simultaneas maximas (ajustables con PAYLAB_WEBHOOK_BATCH / _CONCURRENCY). */
    @org.springframework.beans.factory.annotation.Value("${paylab.webhook-batch:200}") private int batch;
    @org.springframework.beans.factory.annotation.Value("${paylab.webhook-concurrency:64}") private int concurrency;
    private final java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor();

    /**
     * Entrega en paralelo (hilos virtuales, con tope de concurrencia): en serie no pasaba de ~10/s y bajo carga
     * el trabajo se acumulaba. Espera a que termine el lote antes del siguiente ciclo. Sin garantia de orden entre
     * eventos, como en las pasarelas reales (Stripe lo advierte expresamente).
     */
    @Scheduled(fixedDelay = 500)
    public void dispatch() {
        List<Due> due = claim();
        if (due.isEmpty()) return;
        var gate = new java.util.concurrent.Semaphore(Math.max(1, concurrency));
        List<java.util.concurrent.Future<?>> fs = new java.util.ArrayList<>(due.size());
        for (Due d : due) {
            fs.add(pool.submit(() -> {
                gate.acquireUninterruptibly();
                try { deliver(d); } catch (RuntimeException e) { Events.log("webhook_dispatch_error", "event_id", d.id(), "error", e.getClass().getSimpleName()); }
                finally { gate.release(); }
            }));
        }
        for (var f : fs) { try { f.get(); } catch (Exception ignored) { /* ya registrado dentro de la tarea */ } }
    }

    /** Reclama eventos vencidos con SKIP LOCKED y adelanta su proximo intento (si el proceso muere, se reintenta). */
    @Transactional
    List<Due> claim() {
        List<Due> due = db.sql("""
            SELECT id, merchant_id, session_id, type, payload, attempts FROM webhook_events
            WHERE status='PENDING' AND next_attempt_at <= now() ORDER BY next_attempt_at LIMIT ? FOR UPDATE SKIP LOCKED""")
            .param(Math.max(1, batch)).query(Due.class).list();
        for (Due d : due) db.sql("UPDATE webhook_events SET next_attempt_at = now() + interval '2 minutes' WHERE id=?").param(d.id()).update();
        return due;
    }

    @SuppressWarnings("unchecked")
    private void deliver(Due d) {
        var m = merchants.find(d.merchantId()).orElse(null);
        int attempt = d.attempts() + 1; Integer code = null;
        if (m == null) { finish(d, "FAILED", attempt, null); return; }
        var adapter = registry.of(m.profile());
        MDC.put("merchant_id", d.merchantId());
        try {
            Map<String, Object> pl = om.readValue(d.payload(), new TypeReference<>() {});
            var ev = new NotificationEvent(d.id(), d.type(), ((Number) pl.get("created")).longValue(), (Map<String, Object>) pl.get("session"));
            Notification n = adapter.buildNotification(m, merchants.config(m), ev, attempt);
            if (n == null) { finish(d, "SKIPPED", d.attempts(), null); MDC.remove("merchant_id"); return; }
            code = clientFor(adapter.deliveryTimeoutSeconds()).post().uri(n.url()).headers(h -> n.headers().forEach(h::set)).body(n.body())
                    .exchange((req, res) -> res.getStatusCode().value());
        } catch (Exception e) { code = null; }
        long[] backoff = adapter.retryBackoffSeconds();
        boolean ok = code != null && adapter.delivered(code);
        if (ok) { finish(d, "DELIVERED", attempt, code); Events.log("webhook_sent", "event_id", d.id(), "attempt", attempt, "http", code, "profile", m.profile()); }
        else if (attempt > backoff.length) { finish(d, "FAILED", attempt, code); Events.log("webhook_failed", "event_id", d.id(), "attempt", attempt, "http", code, "final", true, "profile", m.profile()); }
        else {
            db.sql("UPDATE webhook_events SET attempts=?, last_http=?, next_attempt_at = now() + (? * interval '1 second') WHERE id=?")
              .params(attempt, code, backoff[attempt - 1], d.id()).update();
            Events.log("webhook_failed", "event_id", d.id(), "attempt", attempt, "http", code, "final", false, "profile", m.profile());
        }
        MDC.remove("merchant_id");
    }
    /** Un cliente por valor de timeout; sin seguir redirecciones. */
    private RestClient clientFor(int seconds) {
        return clients.computeIfAbsent(seconds, s -> {
            var hc = java.net.http.HttpClient.newBuilder().connectTimeout(java.time.Duration.ofSeconds(3))
                    .followRedirects(java.net.http.HttpClient.Redirect.NEVER).build();
            var f = new org.springframework.http.client.JdkClientHttpRequestFactory(hc);
            f.setReadTimeout(java.time.Duration.ofSeconds(s));
            return RestClient.builder().requestFactory(f).build();
        });
    }
    private void finish(Due d, String status, int attempts, Integer code) {
        db.sql("UPDATE webhook_events SET status=?, attempts=?, last_http=? WHERE id=?").params(status, attempts, code, d.id()).update();
    }
}
