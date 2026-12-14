package com.paylab.core.authorizer;

import com.paylab.core.config.Props;
import java.util.Map;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

/** Autorizador: habla con el adquirente/emisor simulado (red cde). Fase 1: JSON; ISO 8583 con jPOS en fase 1b. */
@Component
public class AcquirerClient {
    public record Response(String code, String authCode, String rrn, String message) {}
    private final RestClient http; private final Props props;
    public AcquirerClient(RestClient http, Props props) { this.http = http; this.props = props; }

    @SuppressWarnings("unchecked")
    public Response authorize(String merchantId, String pan, int m, int y, long amount, String currency, String stan, String threeDs) {
        try {
            Map<String, Object> r = http.post().uri(props.acquirerUrl() + "/authorize")
                    .body(Map.of("merchant_id", merchantId, "pan", pan, "exp_month", m, "exp_year", y,
                            "amount", amount, "currency", currency, "stan", stan, "three_ds", threeDs))
                    .retrieve().body(Map.class);
            if (r == null || r.get("response_code") == null) return new Response("96", null, null, "respuesta invalida");
            return new Response(String.valueOf(r.get("response_code")), (String) r.get("auth_code"),
                    (String) r.get("rrn"), (String) r.get("message"));
        } catch (Exception e) { return new Response("96", null, null, "adquirente no disponible"); }
    }
}
