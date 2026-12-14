package com.paylab.core.provider.payu;

import static org.junit.jupiter.api.Assertions.*;

import com.paylab.core.merchant.Merchant;
import com.paylab.core.provider.NotificationEvent;
import com.paylab.core.provider.payu.PayuSign.Algo;
import java.math.BigDecimal;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

class PayuAdapterTest {
    static final String K = "lab_key_0123456789abcdef";
    /** PayuState sin dependencias: solo se usa su logica pura; las lecturas se sobreescriben. */
    static class FakeState extends PayuState {
        final Map<String, String> order; final Optional<Attempt> att;
        FakeState(Map<String, String> o, Optional<Attempt> a) { super(null, null); order = o; att = a; }
        @Override public Optional<Map<String, String>> orderOfSession(String id) { return Optional.of(order); }
        @Override public Optional<Attempt> lastAttempt(String id) { return att; }
    }
    static Map<String, String> form(String body) {
        Map<String, String> m = new LinkedHashMap<>();
        for (String p : body.split("&")) { int i = p.indexOf('='); m.put(URLDecoder.decode(p.substring(0, i), StandardCharsets.UTF_8), URLDecoder.decode(p.substring(i + 1), StandardCharsets.UTF_8)); }
        return m;
    }
    static Merchant mer() { return new Merchant("mer_payu_7100101", "x", null, null, "http://payu-recv:9300/confirmation/1", "", "localhost", "payu", "login", ""); }
    static NotificationEvent ev(String status, long amount) {
        Map<String, Object> s = new LinkedHashMap<>();
        s.put("id", "ses_x"); s.put("status", status); s.put("reference", "REF-1"); s.put("amount", amount); s.put("currency", "COP");
        s.put("payment", Map.of("brand", "visa", "last4", "1111", "auth_code", "123456"));
        return new NotificationEvent("evt_1", "payment." + status.toLowerCase(), 1_800_000_000L, s);
    }

    @Test void confirmationApproved() {
        var order = Map.of("orderId", "712345678", "tx", "11111111-1111-4111-8111-111111111111", "algo", "MD5", "test", "1", "description", "d");
        var ad = new PayuAdapter(new FakeState(order, Optional.of(new PayuState.Attempt("approved", "00", "123456", "411111", "1111", "visa"))), null);
        var n = ad.buildNotification(mer(), Map.of("api_key", K, "merchant_id", "7100101"), ev("APPROVED", 2_000_000), 2);
        assertEquals("http://payu-recv:9300/confirmation/1", n.url());
        assertEquals("application/x-www-form-urlencoded", n.headers().get("Content-Type"));
        var f = form(n.body());
        assertEquals("4", f.get("state_pol")); assertEquals("1", f.get("response_code_pol")); assertEquals("20000.00", f.get("value"));
        assertEquals("712345678", f.get("reference_pol")); assertEquals("REF-1", f.get("reference_sale")); assertEquals("2", f.get("attempts"));
        assertEquals("************1111", f.get("cc_number"));
        // value=20000.00 -> new_value "20000.0" (regla de confirmacion)
        assertEquals(PayuSign.digest(Algo.MD5, K + "~7100101~REF-1~20000.0~COP~4", K), f.get("sign"));
        assertFalse(n.body().contains(K));
    }
    @Test void confirmationDeclinedMapsCodes() {
        var order = Map.of("orderId", "7", "tx", "t", "algo", "SHA256");
        var ad = new PayuAdapter(new FakeState(order, Optional.of(new PayuState.Attempt("declined", "51", null, "411111", "1111", "visa"))), null);
        var f = form(ad.buildNotification(mer(), Map.of("api_key", K, "merchant_id", "7100101"), ev("DECLINED", 15026), 1).body());
        assertEquals("6", f.get("state_pol")); assertEquals("6", f.get("response_code_pol")); assertEquals("INSUFFICIENT_FUNDS", f.get("response_message_pol"));
        assertEquals("150.26", f.get("value"));
        assertEquals(PayuSign.digest(Algo.SHA256, K + "~7100101~REF-1~150.26~COP~6", K), f.get("sign"));
    }
    @Test void confirmationExpiredAndCancelledAndHmac() {
        var order = Map.of("orderId", "7", "tx", "t", "algo", "HMAC-SHA256");
        var ad = new PayuAdapter(new FakeState(order, Optional.empty()), null);
        var f = form(ad.buildNotification(mer(), Map.of("api_key", K, "merchant_id", "7100101", "hmac_secret", "s3cr3t-lab-hmac-key"), ev("EXPIRED", 1000), 1).body());
        assertEquals("5", f.get("state_pol"));
        assertEquals(PayuSign.digest(Algo.HMAC_SHA256, K + "~7100101~REF-1~10.0~COP~5", "s3cr3t-lab-hmac-key"), f.get("sign"));
        assertEquals("6", form(ad.buildNotification(mer(), Map.of("api_key", K, "merchant_id", "7100101"), ev("CANCELLED", 1000), 1).body()).get("state_pol"));
    }
    @Test void noNotificationForNonFinalStatesAndDeliveredIs200Only() {
        var ad = new PayuAdapter(new FakeState(Map.of("orderId", "1", "tx", "t"), Optional.empty()), null);
        assertNull(ad.buildNotification(mer(), Map.of("api_key", K, "merchant_id", "1"), ev("CREATED", 1000), 1));
        assertTrue(ad.delivered(200)); assertFalse(ad.delivered(204)); assertFalse(ad.delivered(409)); assertFalse(ad.delivered(500));
        assertEquals(5, ad.retryBackoffSeconds().length);
    }
    @Test void stateTable() { // ficha sec. 7: APPROVED 4/4, DECLINED 6/6, ERROR 104/6, EXPIRED 5/5, PENDING 7/7
        var st = new PayuState(null, null);
        assertEquals(4, st.map("APPROVED", Optional.empty(), null).lapState());
        assertEquals(6, st.map("DECLINED", Optional.empty(), null).lapState());
        var e = st.map("ERROR", Optional.empty(), null); assertEquals(104, e.lapState()); assertEquals(6, e.polState());
        assertEquals(5, st.map("EXPIRED", Optional.empty(), null).polState());
        assertEquals(7, st.map("PENDING_AUTH", Optional.empty(), null).lapState());
        assertEquals("EXPIRED_CARD", st.map("DECLINED", Optional.of(new PayuState.Attempt("d", "54", null, null, null, null)), null).responseName());
        assertEquals(9, st.map("DECLINED", Optional.empty(), "EXPIRED_CARD").polCode());
    }
    @Test void confirmationUrlHostMustMatchRegistered() {
        String reg = "http://payu-recv:9300/confirmation/1";
        assertTrue(PayuOrders.sameHostAsRegistered("http://payu-recv:9300/otra", reg));
        assertFalse(PayuOrders.sameHostAsRegistered("http://evil.example/x", reg));
        assertFalse(PayuOrders.sameHostAsRegistered("http://payu-recv@evil.example/x", reg));
        assertFalse(PayuOrders.sameHostAsRegistered("ftp://payu-recv/x", reg));
        assertFalse(PayuOrders.sameHostAsRegistered(null, reg));
    }
}
