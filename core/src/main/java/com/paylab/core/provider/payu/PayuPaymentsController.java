package com.paylab.core.provider.payu;

import com.fasterxml.jackson.databind.JsonNode;
import com.paylab.core.checkout.CheckoutService;
import com.paylab.core.obs.Events;
import com.paylab.core.security.ApiException;
import com.paylab.core.security.LabRequestFilter;
import com.paylab.core.session.SessionRow;
import com.paylab.core.util.Luhn;
import jakarta.servlet.http.HttpServletRequest;
import java.math.BigDecimal;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/**
 * Payments API 4.0: POST /payu/payments-api/4.0/service.cgi (PayU: api.payulatam.com/payments-api/4.0/service.cgi).
 * Comandos: PING, GET_PAYMENT_METHODS, GET_BANKS_LIST, SUBMIT_TRANSACTION (tarjeta, AUTHORIZATION_AND_CAPTURE, COP/Colombia).
 * El PAN llega en el cuerpo JSON: se pasa directo al flujo del nucleo ({@code CheckoutService.pay} -> {@code CardVault.tokenize} -> autorizador),
 * nunca se registra y no se guarda en el estado del perfil.
 */
@RestController
public class PayuPaymentsController {
    private static final Set<String> CURRENCIES = Set.of("COP", "USD", "CLP", "MXN", "BRL", "ARS", "PEN");
    private final PayuApi api; private final PayuOrders orders; private final CheckoutService checkout; private final PayuState state;
    public PayuPaymentsController(PayuApi api, PayuOrders orders, CheckoutService checkout, PayuState state) {
        this.api = api; this.orders = orders; this.checkout = checkout; this.state = state; }

    @PostMapping(path = "/payu/payments-api/4.0/service.cgi", consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<String> service(@RequestBody byte[] body, HttpServletRequest http) {
        try {
            var r = api.authenticate(body, http, "payments");
            switch (r.command()) {
                case "PING": return PayuApi.json(200, PayuApi.m("code", "SUCCESS", "error", null, "transactionResponse", null));
                case "GET_PAYMENT_METHODS": return PayuApi.json(200, PayuApi.m("code", "SUCCESS", "error", null, "paymentMethods", methods()));
                case "GET_BANKS_LIST": return banks(r);
                case "SUBMIT_TRANSACTION": return submit(r, http);
                default: throw new PayuApi.Fail("Unsupported command");
            }
        } catch (PayuApi.Fail f) {
            return PayuApi.json(f.http, PayuApi.m("code", "ERROR", "error", f.getMessage(), "transactionResponse", null));
        }
    }

    /** Medios soportados por el laboratorio (solo tarjeta de credito). Los ids son de laboratorio salvo donde la doc los muestra (MASTERCARD=10, VISA=2). */
    private static List<Object> methods() {
        List<Object> l = new ArrayList<>();
        for (String[] m : new String[][]{{"2", "VISA"}, {"10", "MASTERCARD"}, {"5", "AMEX"}})
            l.add(PayuApi.m("id", m[0], "description", m[1], "country", "CO", "enabled", true, "reason", null));
        return l;
    }

    private ResponseEntity<String> banks(PayuApi.Req r) {
        JsonNode i = r.root().get("bankListInformation");
        if (i == null || !"PSE".equals(PayuApi.text(i.get("paymentMethod"))) || !"CO".equals(PayuApi.text(i.get("paymentCountry")))) throw new PayuApi.Fail("Invalid parameters");
        // PSE no esta implementado en el laboratorio: lista fija y minima (nombres de la doc; ids de laboratorio).
        List<Object> b = new ArrayList<>();
        b.add(PayuApi.m("id", "0", "description", "A continuacion seleccione su banco", "pseCode", "0"));
        b.add(PayuApi.m("id", "00000000-0000-4000-8000-000000001040", "description", "BANCO AGRARIO", "pseCode", "1040"));
        b.add(PayuApi.m("id", "00000000-0000-4000-8000-000000001051", "description", "BANCO DAVIVIENDA", "pseCode", "1051"));
        return PayuApi.json(200, PayuApi.m("code", "SUCCESS", "error", null, "banks", b));
    }

    // ------------------------------------------------------------------ SUBMIT_TRANSACTION
    private ResponseEntity<String> submit(PayuApi.Req r, HttpServletRequest http) {
        JsonNode tx = r.root().get("transaction");
        if (tx == null || !tx.isObject()) throw new PayuApi.Fail("Invalid parameters");
        JsonNode order = tx.get("order"), card = tx.get("creditCard");
        if (order == null || !order.isObject()) throw new PayuApi.Fail("The order is required");
        if (tx.get("creditCardTokenId") != null) throw new PayuApi.Fail("creditCardTokenId is not supported by the lab");
        if (card == null || !card.isObject()) throw new PayuApi.Fail("The credit card is required");
        var cred = r.cred();
        // --- tipo, pais, dispositivo
        if (!"AUTHORIZATION_AND_CAPTURE".equals(PayuApi.text(tx.get("type")))) throw new PayuApi.Fail("Unsupported transaction type");
        if (!"CO".equals(PayuApi.text(tx.get("paymentCountry")))) throw new PayuApi.Fail("Unsupported payment country");
        String device = PayuApi.text(tx.get("deviceSessionId"));
        if (device == null || device.isBlank() || device.length() > 255) throw new PayuApi.Fail("The deviceSessionId is required");
        String pip = PayuApi.text(tx.get("ipAddress"));
        if (pip == null || !pip.matches("[0-9a-fA-F:.]{3,45}")) throw new PayuApi.Fail("The ipAddress is invalid");
        String ua = PayuApi.text(tx.get("userAgent")); if (ua != null && ua.length() > 255) throw new PayuApi.Fail("Invalid parameters");
        String cookie = PayuApi.text(tx.get("cookie")); if (cookie != null && cookie.length() > 255) throw new PayuApi.Fail("Invalid parameters");
        // --- orden
        String acc = PayuApi.text(order.get("accountId")), ref = PayuApi.text(order.get("referenceCode")), desc = PayuApi.text(order.get("description")), sig = PayuApi.text(order.get("signature"));
        if (acc == null || !acc.equals(cred.accountId())) throw new PayuApi.Fail("The accountId is invalid");
        if (ref == null || !ref.matches("[A-Za-z0-9_.:-]{1,64}")) throw new PayuApi.Fail("The referenceCode is invalid");
        if (desc == null || desc.isBlank() || desc.length() > 255) throw new PayuApi.Fail("The description is invalid");
        JsonNode txv = order.path("additionalValues").path("TX_VALUE");
        if (!txv.path("value").isNumber() && !(txv.path("value").isTextual())) throw new PayuApi.Fail("The TX_VALUE is required");
        BigDecimal value; String currency = PayuApi.text(txv.get("currency"));
        try { value = new BigDecimal(txv.get("value").asText()); } catch (NumberFormatException e) { throw new PayuApi.Fail("The TX_VALUE is invalid"); }
        if (value.signum() <= 0 || value.stripTrailingZeros().scale() > 2 || value.movePointRight(2).compareTo(BigDecimal.valueOf(99_999_999L)) > 0)
            throw new PayuApi.Fail("The TX_VALUE is invalid");
        if (currency == null || !CURRENCIES.contains(currency)) throw new PayuApi.Fail("The currency is invalid");
        // --- firma: ApiKey~merchantId~referenceCode~TX_VALUE~currency (algoritmo por longitud). Mismo mensaje para falta/invalida.
        PayuSign.Algo algo = PayuSign.algoByLength(sig);
        if (algo == null || !sig.matches("[A-Fa-f0-9]+") || !PayuSign.matchesAny(algo,
                PayuSign.paymentsMessages(cred.apiKey(), cred.merchantId(), ref, value, currency), cred.hmacKey(), sig)) {
            Events.log("auth_failed", "profile", "payu", "scope", "payments_order_signature", "merchant_id", cred.m().id());
            throw new PayuApi.Fail("Invalid signature");
        }
        String notify = PayuApi.text(order.get("notifyUrl"));
        if (notify != null && !PayuOrders.sameHostAsRegistered(notify, cred.m().webhookUrl())) {
            Events.log("payu_confirmation_url_rejected", "merchant_id", cred.m().id());
            throw new PayuApi.Fail("The notifyUrl host is not registered for this merchant");
        }
        Map<String, String> extra = new LinkedHashMap<>();
        extra.put("channel", "api");
        String lang = PayuApi.text(order.get("language")); if (lang != null && lang.matches("[a-z]{2}")) extra.put("language", lang);
        JsonNode buyer = order.get("buyer");
        if (buyer != null && buyer.isObject()) {
            String em = PayuApi.text(buyer.get("emailAddress")), fn = PayuApi.text(buyer.get("fullName"));
            if (em != null) { if (!em.matches("[^@\\s<>\"]{1,64}@[^@\\s<>\"]{1,190}")) throw new PayuApi.Fail("The buyer email is invalid"); extra.put("buyerEmail", em); }
            if (fn != null) extra.put("buyerFullName", fn.substring(0, Math.min(150, fn.length())));
        }
        JsonNode ep = tx.get("extraParameters");
        int inst = 1;
        if (ep != null && ep.hasNonNull("INSTALLMENTS_NUMBER")) {
            inst = ep.get("INSTALLMENTS_NUMBER").asInt(0);
            if (inst < 1 || inst > 36) throw new PayuApi.Fail("INSTALLMENTS_NUMBER is invalid");
        }
        extra.put("installments", String.valueOf(inst));
        // --- tarjeta (validacion de formato; nada de esto se registra)
        String pan = PayuApi.text(card.get("number")), cvv = PayuApi.text(card.get("securityCode")), exp = PayuApi.text(card.get("expirationDate")),
                holder = PayuApi.text(card.get("name")), method = PayuApi.text(tx.get("paymentMethod"));
        if (pan == null) pan = "";
        pan = pan.replaceAll("[ -]", "");
        if (!pan.matches("\\d{12,19}") || cvv == null || !cvv.matches("\\d{3,4}") || exp == null || !exp.matches("\\d{4}/(0[1-9]|1[0-2])")
                || holder == null || holder.isBlank() || holder.length() > 60 || method == null || !Set.of("VISA", "MASTERCARD", "AMEX").contains(method))
            throw new PayuApi.Fail("The credit card data is invalid");
        boolean test = r.test();
        int y = Integer.parseInt(exp.substring(0, 4)), mo = Integer.parseInt(exp.substring(5));
        // --- crea la orden (misma regla de referencias que WebCheckout)
        PayuOrders.Created c;
        try {
            c = orders.create(new PayuOrders.NewOrder(ref, desc, value.movePointRight(2).longValueExact(), currency, cred, PayuSign.Algo.MD5, test, null, extra));
        } catch (PayuOrders.Conflict e) { throw new PayuApi.Fail("The reference code is not available"); }
          catch (ApiException e) { throw new PayuApi.Fail("The order could not be created"); }
        if (c.resumed()) throw new PayuApi.Fail("The reference code is already in use"); // la API no reanuda: cada SUBMIT es una transaccion nueva
        SessionRow s = c.session();
        // --- decisiones de PASARELA antes de autorizar (no pasan por el adquirente): tarjeta invalida/vencida/regla de sandbox
        String gw = null;
        if (!Luhn.valid(pan) || !brandMatches(method, pan)) gw = "INVALID_CARD";
        else if (YearMonth.of(y, mo).isBefore(YearMonth.now())) gw = "EXPIRED_CARD";
        else if (test && ("REJECTED".equalsIgnoreCase(holder.trim()) || "666".equals(cvv) || "6666".equals(cvv))) gw = "PAYMENT_NETWORK_REJECTED"; // regla publica de sandbox (ficha, sec. 8)
        if (gw != null) {
            orders.markGateway(cred.m().id(), s, c.data(), gw);
            orders.sessions().finalizeSession(s, "DECLINED", "payment.declined");
            Events.log("payu_gateway_decline", "session_id", s.id(), "code", gw);
        } else {
            // --- autorizacion del NUCLEO: antifraude, boveda (tokeniza el PAN), adquirente. exp MM/YY.
            var o = checkout.pay(s, pan, exp.substring(5) + "/" + exp.substring(2, 4), cvv, holder, LabRequestFilter.clientIp(http), ua);
            SessionRow now = orders.sessions().findAny(s.id()).orElse(s);
            if (o.next() == CheckoutService.Next.THREEDS || now.status().equals("THREEDS_REQUIRED")) {
                // La Payments API de PayU maneja 3DS por otro flujo (NO VERIFICADO en sandbox); el laboratorio no lo emula por API: se declina.
                orders.markGateway(cred.m().id(), s, c.data(), "CREDIT_CARD_NOT_AUTHORIZED_FOR_INTERNET_TRANSACTIONS");
                orders.sessions().finalizeSession(now, "DECLINED", "payment.declined");
            } else if (now.open()) { // fallo tecnico del adquirente (91/96) o entrada invalida: la transaccion termina en ERROR
                orders.sessions().finalizeSession(now, "ERROR", null);
            }
        }
        pan = null; cvv = null;
        SessionRow fin = orders.sessions().findAny(s.id()).orElse(s);
        var att = state.lastAttempt(s.id());
        var st = state.map(fin.status(), att, gw != null ? gw : c.data().get("gw"));
        if (fin.status().equals("ERROR"))
            return PayuApi.json(200, PayuApi.m("code", "ERROR", "error", "Transaction could not be processed", "transactionResponse", null));
        var tr = new LinkedHashMap<String, Object>();
        tr.put("orderId", Long.parseLong(c.data().get("orderId"))); tr.put("transactionId", c.data().get("tx")); tr.put("state", st.txState());
        tr.put("paymentNetworkResponseCode", null); tr.put("paymentNetworkResponseErrorMessage", null);
        tr.put("trazabilityCode", att.map(PayuState.Attempt::authCode).orElse(null));
        tr.put("authorizationCode", fin.status().equals("APPROVED") ? att.map(PayuState.Attempt::authCode).orElse(null) : null);
        tr.put("pendingReason", null); tr.put("responseCode", st.responseName()); tr.put("errorCode", null);
        tr.put("responseMessage", fin.status().equals("APPROVED") ? "Approved" : null);
        tr.put("transactionDate", null); tr.put("transactionTime", null); tr.put("operationDate", System.currentTimeMillis());
        tr.put("referenceQuestionnaire", null); tr.put("extraParameters", PayuApi.m("BANK_REFERENCED_CODE", "CREDIT"));
        return PayuApi.json(200, PayuApi.m("code", "SUCCESS", "error", null, "transactionResponse", tr));
    }

    private static boolean brandMatches(String method, String pan) {
        return switch (method) { case "VISA" -> "visa".equals(Luhn.brand(pan)); case "MASTERCARD" -> "mastercard".equals(Luhn.brand(pan));
            case "AMEX" -> "amex".equals(Luhn.brand(pan)); default -> false; };
    }
}
