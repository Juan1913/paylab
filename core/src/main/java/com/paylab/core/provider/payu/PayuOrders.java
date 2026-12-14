package com.paylab.core.provider.payu;

import com.paylab.core.config.Props;
import com.paylab.core.obs.Events;
import com.paylab.core.security.ApiException;
import com.paylab.core.session.SessionRow;
import com.paylab.core.session.SessionService;
import java.net.URI;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.stereotype.Service;

/** Alta de ordenes PayU sobre sesiones canonicas (compartido por WebCheckout y Payments API). */
@Service
public class PayuOrders {
    public static class Conflict extends RuntimeException { public Conflict(String m) { super(m); } }
    /** @param extra campos opcionales ya validados (buyerEmail, extra1..3, tax, taxReturnBase, language, channel...) */
    public record NewOrder(String referenceCode, String description, long amountMinor, String currency, PayuMerchants.Cred cred,
                           PayuSign.Algo algo, boolean test, String responseUrl, Map<String, String> extra) {}
    public record Created(SessionRow session, Map<String, String> data, boolean resumed) {}

    private final SessionService sessions; private final PayuState state; private final Props props;
    public PayuOrders(SessionService s, PayuState st, Props p) { sessions = s; state = st; props = p; }

    public SessionService sessions() { return sessions; }

    /**
     * Regla de referencias (decision de laboratorio, la doc dice "referencia unica por pago"): si hay una orden APPROVED con la misma
     * referencia se rechaza; si hay una abierta con mismo monto/moneda se reanuda; si esta en curso (3DS) se rechaza; si todas terminaron
     * sin aprobar (declinada/expirada/cancelada/error) se crea una orden nueva con la misma referencia (el comercio recibe varias
     * confirmaciones con el mismo reference_sale, como documenta PayU para los reintentos de pago).
     */
    public synchronized Created create(NewOrder o) {
        String mid = o.cred().m().id();
        for (String orderId : state.ordersOfReference(mid, o.referenceCode())) {
            var ref = state.refs().find(PayuState.PROFILE, "order", orderId, mid);
            if (ref.isEmpty()) continue;
            var s = sessions.find(ref.get().sessionId(), mid);
            if (s.isEmpty()) continue;
            switch (s.get().status()) {
                case "APPROVED" -> throw new Conflict("reference_already_approved");
                case "THREEDS_REQUIRED" -> throw new Conflict("transaction_in_progress");
                case "CREATED", "PENDING_AUTH" -> {
                    if (s.get().amount() != o.amountMinor() || !s.get().currency().equals(o.currency())) throw new Conflict("reference_in_use");
                    return new Created(s.get(), ref.get().data(), true);
                }
                default -> { }
            }
        }
        String orderId = state.newOrderId(), tx = PayuState.newTransactionId();
        String ret = o.responseUrl() != null ? o.responseUrl() : props.publicBaseUrl() + "/payu/ppp-web-gateway-payu/receipt";
        var res = sessions.create(o.cred().m(), "payu-" + orderId, new SessionService.CreateReq(o.referenceCode(), o.amountMinor(), o.currency(), ret, null));
        SessionRow s = sessions.find((String) res.body().get("id"), mid).orElseThrow();
        Map<String, String> d = new LinkedHashMap<>(o.extra());
        d.put("orderId", orderId); d.put("tx", tx); d.put("referenceCode", o.referenceCode()); d.put("description", o.description());
        d.put("accountId", o.cred().accountId()); d.put("algo", o.algo().label()); d.put("test", o.test() ? "1" : "0");
        d.put("responseUrlGiven", o.responseUrl() != null ? "1" : "0"); d.put("created", String.valueOf(System.currentTimeMillis()));
        state.createOrder(mid, s, d);
        Events.log("payu_session_created", "merchant_id", mid, "session_id", s.id(), "order_id", orderId, "amount", o.amountMinor(), "currency", o.currency(),
                "channel", d.getOrDefault("channel", "webcheckout"));
        return new Created(s, d, false);
    }

    /** Anota el codigo de rechazo decidido por la pasarela (p. ej. regla de sandbox). */
    public void markGateway(String merchantId, SessionRow s, Map<String, String> data, String code) {
        data.put("gw", code); state.update(merchantId, s, data);
    }

    /** Host del confirmationUrl/notifyUrl debe ser el del webhook registrado; el destino real SIEMPRE es el registrado. */
    public static boolean sameHostAsRegistered(String url, String registered) {
        try {
            if (url == null || url.length() > 2048) return false;
            URI u = URI.create(url), r = URI.create(registered);
            return ("http".equals(u.getScheme()) || "https".equals(u.getScheme())) && u.getUserInfo() == null
                    && u.getHost() != null && u.getHost().equalsIgnoreCase(r.getHost());
        } catch (IllegalArgumentException e) { return false; }
    }

    public static String apiMessage(ApiException e) { return e.code; }
}
