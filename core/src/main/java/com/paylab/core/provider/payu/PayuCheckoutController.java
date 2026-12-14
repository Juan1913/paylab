package com.paylab.core.provider.payu;

import com.paylab.core.config.Props;
import com.paylab.core.obs.Events;
import com.paylab.core.security.ApiException;
import com.paylab.core.security.LabRequestFilter;
import com.paylab.core.security.RateLimiter;
import jakarta.servlet.http.HttpServletRequest;
import java.math.BigDecimal;
import java.net.URI;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.util.MultiValueMap;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.util.HtmlUtils;

/**
 * WebCheckout: POST de formulario a /payu/ppp-web-gateway-payu/ (en PayU real: checkout.payulatam.com/ppp-web-gateway-payu/).
 * El formulario va firmado (ApiKey~merchantId~referenceCode~amount~currency); se valida y se redirige a la pagina alojada del nucleo.
 */
@RestController
public class PayuCheckoutController {
    private static final java.util.Set<String> CURRENCIES = java.util.Set.of("COP", "USD", "CLP", "MXN", "BRL", "ARS", "PEN");
    private final PayuMerchants merchants; private final PayuOrders orders; private final RateLimiter limiter; private final Props props;
    public PayuCheckoutController(PayuMerchants m, PayuOrders o, RateLimiter l, Props p) { merchants = m; orders = o; limiter = l; props = p; }

    @PostMapping(path = {"/payu/ppp-web-gateway-payu/", "/payu/ppp-web-gateway-payu"}, consumes = MediaType.APPLICATION_FORM_URLENCODED_VALUE)
    public ResponseEntity<String> submit(@RequestParam MultiValueMap<String, String> raw, HttpServletRequest req) {
        String ip = LabRequestFilter.clientIp(req);
        if (!limiter.allow("payu-form:" + ip, 30, 60_000)) {
            Events.log("rate_limited", "scope", "payu_form", "profile", "payu");
            return page(429, "Demasiadas solicitudes", "Intenta de nuevo en un momento.");
        }
        // 1. Parametros: exactamente un valor por campo (HPP), longitudes y formatos
        Map<String, String> f = new LinkedHashMap<>();
        for (String k : new String[]{"merchantId", "accountId", "referenceCode", "description", "amount", "currency", "signature", "algorithmSignature",
                "test", "responseUrl", "confirmationUrl", "buyerEmail", "tax", "taxReturnBase", "extra1", "extra2", "extra3",
                "paymentMethods", "iin", "pseBanks", "buyerFullName", "telephone"}) {
            var v = raw.get(k);
            if (v == null || v.isEmpty()) continue;
            if (v.size() > 1 || v.get(0).length() > 2048) return invalid(ip, "duplicate_or_long");
            f.put(k, v.get(0));
        }
        for (String k : new String[]{"merchantId", "accountId", "referenceCode", "description", "amount", "currency", "signature"})
            if (f.get(k) == null || f.get(k).isBlank()) return invalid(ip, "missing_" + k);
        if (!f.get("merchantId").matches("\\d{1,12}") || !f.get("accountId").matches("\\d{1,6}")
                || !f.get("referenceCode").matches("[A-Za-z0-9_.:-]{1,64}")      // lab: max 64 (el nucleo guarda reference <= 64; PayU admite 255)
                || f.get("description").length() > 255 || !f.get("currency").matches("[A-Z]{3}") || !CURRENCIES.contains(f.get("currency"))
                || !f.get("amount").matches("\\d{1,10}(\\.\\d{1,2})?") || !f.get("signature").matches("[A-Fa-f0-9]{32,64}")
                || f.getOrDefault("buyerEmail", "a@b.co").length() > 255 || !f.getOrDefault("buyerEmail", "a@b.co").matches("[^@\\s<>\"]{1,64}@[^@\\s<>\"]{1,190}")
                || (f.get("tax") != null && !f.get("tax").matches("\\d{1,10}(\\.\\d{1,2})?"))
                || (f.get("taxReturnBase") != null && !f.get("taxReturnBase").matches("\\d{1,10}(\\.\\d{1,2})?"))
                || (f.get("test") != null && !f.get("test").matches("0|1|true|false"))
                || (f.get("paymentMethods") != null && f.get("paymentMethods").length() > 255)
                || (f.get("iin") != null && f.get("iin").length() > 2048) || (f.get("pseBanks") != null && f.get("pseBanks").length() > 255)
                || f.get("referenceCode").contains(" "))
            return invalid(ip, "bad_format");
        PayuSign.Algo algo = PayuSign.Algo.parse(f.get("algorithmSignature"));
        if (algo == null) return invalid(ip, "bad_algorithm");
        BigDecimal amount = new BigDecimal(f.get("amount"));
        if (amount.signum() <= 0 || amount.movePointRight(2).compareTo(BigDecimal.valueOf(99_999_999L)) > 0) return invalid(ip, "bad_amount");
        if (f.get("tax") != null && f.get("taxReturnBase") != null
                && new BigDecimal(f.get("tax")).add(new BigDecimal(f.get("taxReturnBase"))).compareTo(amount) > 0) return invalid(ip, "tax_exceeds");

        // 2. Comercio + firma (mismo error si el comercio no existe o la firma no coincide: sin enumeracion de comercios)
        if (!limiter.allow("payu-formfail-pre:" + f.get("merchantId"), Math.max(60, props.apiPerMin()), 60_000)) {
            Events.log("rate_limited", "scope", "payu_form_merchant", "profile", "payu");
            return page(429, "Demasiadas solicitudes", "Intenta de nuevo en un momento.");
        }
        var cred = merchants.byMerchantId(f.get("merchantId")).orElse(null);
        boolean sigOk = cred != null && PayuSign.matchesAny(algo, PayuSign.formMessages(cred.apiKey(), cred.merchantId(), f.get("referenceCode"),
                f.get("amount"), f.get("currency"), f.get("paymentMethods"), f.get("iin"), f.get("pseBanks")), cred.hmacKey(), f.get("signature"));
        if (!sigOk) {
            Events.log("auth_failed", "profile", "payu", "scope", "webcheckout_signature");
            if (!limiter.allow("payu-formfail:" + ip, 10, 60_000)) { Events.log("rate_limited", "scope", "payu_form_auth_failures", "profile", "payu");
                return page(429, "Demasiadas solicitudes", "Intenta de nuevo en un momento."); }
            return page(400, "Error en la firma", "La firma del formulario no es valida.");
        }
        // 3. Reglas de negocio (ya autenticado)
        MDCs.put(cred.m().id());
        if (!cred.accountId().equals(f.get("accountId"))) return invalid(ip, "account_mismatch");
        if (f.get("confirmationUrl") != null && !PayuOrders.sameHostAsRegistered(f.get("confirmationUrl"), cred.m().webhookUrl())) {
            Events.log("payu_confirmation_url_rejected", "merchant_id", cred.m().id());
            return page(400, "Parametros invalidos", "confirmationUrl no corresponde al host registrado del comercio.");
        }
        Map<String, String> extra = new LinkedHashMap<>();
        extra.put("channel", "webcheckout");
        for (String k : new String[]{"buyerEmail", "buyerFullName", "extra1", "extra2", "extra3", "tax", "taxReturnBase"})
            if (f.get(k) != null) extra.put(k, f.get(k).length() > 255 ? f.get(k).substring(0, 255) : f.get(k));
        if (extra.containsKey("tax")) extra.put("tax", PayuState.plain(new BigDecimal(extra.get("tax"))));
        boolean test = !"0".equals(f.get("test")) && !"false".equals(f.get("test")); // por defecto sandbox
        try {
            var c = orders.create(new PayuOrders.NewOrder(f.get("referenceCode"), f.get("description"), amount.movePointRight(2).longValueExact(), f.get("currency"),
                    cred, algo, test, f.get("responseUrl"), extra));
            String url = orders.sessions().view(c.session()).get("checkout_url").toString();
            return ResponseEntity.status(HttpStatus.SEE_OTHER).header(HttpHeaders.LOCATION, url).body("");
        } catch (PayuOrders.Conflict e) {
            return page(409, "Referencia no disponible", "Ya existe una transaccion para esta referencia.");
        } catch (ApiException e) {
            Events.log("payu_form_rejected", "merchant_id", cred.m().id(), "reason", e.code);
            return page(400, "Parametros invalidos", "responseUrl no permitido para este comercio.");
        }
    }

    /** Pagina neutra cuando el comercio no envia responseUrl (en PayU real el flujo termina en su propia pagina). Informativa. */
    @GetMapping("/payu/ppp-web-gateway-payu/receipt")
    public ResponseEntity<String> receipt(@RequestParam(required = false) String transactionState, @RequestParam(required = false) String referenceCode) {
        String st = switch (transactionState == null ? "" : transactionState) { case "4" -> "Aprobada"; case "6" -> "Rechazada"; case "5" -> "Expirada";
            case "104" -> "Error"; case "7" -> "Pendiente"; default -> "Desconocido"; };
        String ref = referenceCode == null ? "" : referenceCode.substring(0, Math.min(64, referenceCode.length()));
        return page(200, "Transaccion procesada", "Estado: " + st + (ref.isEmpty() ? "" : " (referencia " + ref + "). Este dato es informativo."));
    }

    private ResponseEntity<String> invalid(String ip, String why) {
        Events.log("payu_form_rejected", "reason", why, "profile", "payu");
        return page(400, "Parametros invalidos", "El formulario no cumple el formato esperado.");
    }

    /** Pagina de error/estado neutra (sin marca ni textos copiados); el contenido va escapado. */
    static ResponseEntity<String> page(int status, String title, String msg) {
        String html = "<!DOCTYPE html><html><head><meta charset=\"utf-8\"><title>" + HtmlUtils.htmlEscape(title) + "</title></head><body style=\"font-family:system-ui,sans-serif;max-width:420px;margin:48px auto\"><h1 style=\"font-size:18px\">"
                + HtmlUtils.htmlEscape(title) + "</h1><p>" + HtmlUtils.htmlEscape(msg) + "</p></body></html>";
        return ResponseEntity.status(status).contentType(MediaType.TEXT_HTML).body(html);
    }

    private static final class MDCs { static void put(String id) { org.slf4j.MDC.put("merchant_id", id); } }
}
