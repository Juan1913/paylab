package com.paylab.core.provider.stripe;

import static org.junit.jupiter.api.Assertions.*;

import com.paylab.core.merchant.Merchant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class StripeTests {
    // Vector: secreto y cuerpo de las pruebas oficiales de stripe-java (WebhookTest) y stripe-python (test_webhook.py);
    // el valor HMAC lo calcula una implementacion independiente (python3 hmac, clave = la cadena whsec_ completa).
    static final String SECRET = "whsec_test_secret";
    static final String PAYLOAD = "{\n  \"id\": \"evt_test_webhook\",\n  \"object\": \"event\"\n}";
    static final long T = 1700000000L;
    static final String V1_FULL_STRING_KEY = "4f1cd7feda9826e746b7d482c4badebb657398df1099e1046364f6196a230150";

    @Test void signatureUsesFullWhsecStringAsKey() {
        assertEquals(V1_FULL_STRING_KEY, StripeSignature.v1(SECRET, T, PAYLOAD));
        // clave "decodificada" (sin prefijo / base64) produciria otra firma: el cierre del punto abierto
        String decoded = StripeSignature.v1("test_secret", T, PAYLOAD);
        assertNotEquals(V1_FULL_STRING_KEY, decoded);
        assertEquals("t=" + T + ",v1=" + V1_FULL_STRING_KEY, StripeSignature.header(SECRET, T, PAYLOAD));
    }
    @Test void verifierMirrorsOfficialClient() {
        String h = StripeSignature.header(SECRET, T, PAYLOAD);
        assertTrue(StripeSignature.verify(h, PAYLOAD, SECRET, T + 10, 300));
        assertFalse(StripeSignature.verify(h, PAYLOAD + " ", SECRET, T + 10, 300));            // cuerpo alterado
        assertFalse(StripeSignature.verify(h, PAYLOAD, "whsec_other", T + 10, 300));          // otro secreto
        assertFalse(StripeSignature.verify(h, PAYLOAD, SECRET, T + 301, 300));                // replay fuera de tolerancia
        assertTrue(StripeSignature.verify(h, PAYLOAD, SECRET, T + 301, 0));                   // tolerancia 0 la desactiva (no usar)
        assertFalse(StripeSignature.verify("t=" + (T + 1000) + ",v1=" + V1_FULL_STRING_KEY, PAYLOAD, SECRET, T + 1000, 300)); // t manipulado
        assertTrue(StripeSignature.verify("t=" + T + ",v0=aa,v1=bad,v1=" + V1_FULL_STRING_KEY + ",x=y", PAYLOAD, SECRET, T, 300)); // varias v1, v0 ignorada
        assertFalse(StripeSignature.verify("t=" + T + ",v0=" + V1_FULL_STRING_KEY, PAYLOAD, SECRET, T, 300));               // solo v0: rechazo
        assertFalse(StripeSignature.verify(null, PAYLOAD, SECRET, T, 300));
        assertFalse(StripeSignature.verify("v1=" + V1_FULL_STRING_KEY, PAYLOAD, SECRET, T, 300));                           // sin t
    }

    @Test void formParsesNestedKeys() {
        var p = StripeForm.parse("mode=payment&line_items%5B0%5D%5Bprice_data%5D%5Bcurrency%5D=usd&line_items[0][price_data][unit_amount]=1000"
                + "&line_items[0][quantity]=2&expand[]=line_items&metadata[a%20b]=x+y&success_url=https%3A%2F%2Fa.test%2F%3Fs%3D%7BCHECKOUT_SESSION_ID%7D");
        assertEquals("payment", p.get("mode"));
        Map<?, ?> li = (Map<?, ?>) ((Map<?, ?>) p.get("line_items")).get("0");
        assertEquals("2", li.get("quantity"));
        assertEquals("1000", ((Map<?, ?>) li.get("price_data")).get("unit_amount"));
        assertEquals("line_items", ((Map<?, ?>) p.get("expand")).get("0"));
        assertEquals("x y", ((Map<?, ?>) p.get("metadata")).get("a b"));
        assertEquals("https://a.test/?s={CHECKOUT_SESSION_ID}", p.get("success_url"));
    }
    @Test void formRejectsPollutionAndAbuse() {
        assertThrows(StripeError.class, () -> StripeForm.parse("mode=payment&mode=setup"));
        assertThrows(StripeError.class, () -> StripeForm.parse("a=1&a[b]=2"));
        assertThrows(StripeError.class, () -> StripeForm.parse("a[b]=1&a=2"));
        assertThrows(StripeError.class, () -> StripeForm.parse("a[b=1"));
        assertThrows(StripeError.class, () -> StripeForm.parse("a[b][c][d][e][f][g]=1"));
        assertThrows(StripeError.class, () -> StripeForm.parse("a=%ZZ"));
        assertThrows(StripeError.class, () -> StripeForm.parse("a%00b=1"));
        assertThrows(StripeError.class, () -> StripeForm.parse("x".repeat(StripeForm.MAX_BYTES + 1)));
    }
    @Test void flattenIsOrderIndependent() {
        assertEquals(StripeForm.flatten(StripeForm.parse("b=2&a[x]=1")), StripeForm.flatten(StripeForm.parse("a[x]=1&b=2")));
        assertNotEquals(StripeForm.flatten(StripeForm.parse("b=2")), StripeForm.flatten(StripeForm.parse("b=3")));
    }

    @Test void keyFormats() {
        String id = "0a1b2c3d", sec = "0123456789abcdef0123456789abcdef";
        assertEquals("sk", StripeKeys.parse("sk_test_lab_" + id + sec).orElseThrow().type());
        assertEquals("rk", StripeKeys.parse("rk_test_lab_" + id + sec).orElseThrow().type());
        assertEquals("pk", StripeKeys.parse("pk_test_lab_" + id + sec).orElseThrow().type());
        assertTrue(StripeKeys.parse("sk_live_lab_" + id + sec).isEmpty());
        assertTrue(StripeKeys.parse("sk_test_" + id + sec).isEmpty());
        assertTrue(StripeKeys.parse("sk_test_lab_" + id + sec + "0").isEmpty());
        assertTrue(StripeKeys.parse(null).isEmpty());
        assertFalse(StripeKeys.mask("sk_test_lab_" + id + sec).contains(sec.substring(0, 20)));
    }

    static Merchant mer() { return new Merchant("mer_x", "x", null, null, "http://h/", "", "localhost,merchantsim", "stripe", "x", ""); }
    static Map<String, Object> ok(String extra) {
        return StripeForm.parse("mode=payment&success_url=http://localhost/ok?s={CHECKOUT_SESSION_ID}&line_items[0][quantity]=2"
                + "&line_items[0][price_data][currency]=usd&line_items[0][price_data][unit_amount]=1099&line_items[0][price_data][product_data][name]=Taza" + extra);
    }
    static final long NOW = 1_800_000_000L;
    static StripeError err(String extra, String drop) {
        String s = "mode=payment&success_url=http://localhost/ok&line_items[0][quantity]=1&line_items[0][price_data][currency]=usd"
                + "&line_items[0][price_data][unit_amount]=500&line_items[0][price_data][product_data][name]=A" + extra;
        if (drop != null) s = s.replace(drop, "");
        String fs = s;
        return assertThrows(StripeError.class, () -> StripeParams.parse(StripeForm.parse(fs), mer(), NOW));
    }

    @Test void checkoutSessionParams() {
        var p = StripeParams.parse(ok("&client_reference_id=ORD-1&metadata[k]=v&expires_at=" + (NOW + 3600)), mer(), NOW);
        assertEquals(2198, p.amount()); assertEquals("usd", p.currency()); assertEquals("ORD-1", p.clientRef());
        assertEquals(NOW + 3600, p.expiresAt()); assertEquals(Map.of("k", "v"), p.metadata());
        assertEquals(NOW + 86400, StripeParams.parse(ok(""), mer(), NOW).expiresAt());           // por defecto 24 h
    }
    @Test void checkoutSessionValidation() {
        assertEquals("parameter_missing", err("", "mode=payment&").code); assertEquals("mode", err("", "mode=payment&").param);
        assertEquals("parameter_unknown", err("&foo=1", null).code);
        assertEquals("mode", err("&mode=x", "mode=payment&").param);
        assertEquals("expires_at", err("&expires_at=" + (NOW + 1799), null).param);                // < 30 min
        assertEquals("expires_at", err("&expires_at=" + (NOW + 86401), null).param);               // > 24 h
        assertEquals("parameter_invalid_integer", err("&expires_at=abc", null).code);
        assertEquals("success_url", err("&success_url=http://evil.example/x", "success_url=http://localhost/ok").param);      // host no registrado
        assertEquals("cancel_url", err("&cancel_url=http://evil.example/x", null).param);
        assertEquals("success_url", err("", "success_url=http://localhost/ok&").param);
        assertEquals("url_invalid", err("&cancel_url=notaurl", null).code);
        assertEquals("amount_too_small", err("&line_items[0][price_data][unit_amount]=0", "line_items[0][price_data][unit_amount]=500&").code);
        assertEquals("client_reference_id", err("&client_reference_id=a b!", null).param);
        assertEquals("line_items[0][price]", err("&line_items[0][price]=price_1", null).param);
        assertThrows(StripeError.class, () -> StripeParams.parse(StripeForm.parse(
                "mode=payment&success_url=http://localhost/o&line_items[0][quantity]=1&line_items[0][price_data][currency]=usd&line_items[0][price_data][unit_amount]=99999999&line_items[0][price_data][product_data][name]=A&line_items[1][quantity]=1&line_items[1][price_data][currency]=usd&line_items[1][price_data][unit_amount]=1&line_items[1][price_data][product_data][name]=B"), mer(), NOW));
        var mix = assertThrows(StripeError.class, () -> StripeParams.parse(StripeForm.parse(
                "mode=payment&success_url=http://localhost/o&line_items[0][quantity]=1&line_items[0][price_data][currency]=usd&line_items[0][price_data][unit_amount]=1&line_items[0][price_data][product_data][name]=A&line_items[1][quantity]=1&line_items[1][price_data][currency]=cop&line_items[1][price_data][unit_amount]=1&line_items[1][price_data][product_data][name]=B"), mer(), NOW));
        assertTrue(mix.getMessage().contains("cannot combine currencies"));
        assertEquals("invalid_request_error", mix.type); assertEquals(400, mix.status);
    }

    @Test void errorJsonShape() {
        var e = new StripeError(400, "invalid_request_error", "parameter_missing", "Missing required param: mode.", "mode");
        assertEquals("{\"error\":{\"code\":\"parameter_missing\",\"message\":\"Missing required param: mode.\",\"param\":\"mode\",\"type\":\"invalid_request_error\"}}", e.toJson());
        assertEquals("{\"error\":{\"message\":\"x\",\"type\":\"idempotency_error\"}}", new StripeError(400, "idempotency_error", null, "x", null).toJson());
        assertFalse(StripeError.safe("a\"b<script>\n").contains("<"));
    }

    @Test void stateMapping() {
        assertEquals("open", StripeViews.sessionStatus("CREATED")); assertEquals("open", StripeViews.sessionStatus("THREEDS_REQUIRED"));
        assertEquals("complete", StripeViews.sessionStatus("APPROVED")); assertEquals("expired", StripeViews.sessionStatus("CANCELLED"));
        assertEquals("paid", StripeViews.paymentStatus("APPROVED")); assertEquals("unpaid", StripeViews.paymentStatus("DECLINED"));
        assertEquals("requires_payment_method", StripeViews.piStatus("CREATED")); assertEquals("processing", StripeViews.piStatus("PENDING_AUTH"));
        assertEquals("requires_action", StripeViews.piStatus("THREEDS_REQUIRED")); assertEquals("succeeded", StripeViews.piStatus("APPROVED"));
        assertEquals("canceled", StripeViews.piStatus("EXPIRED")); assertEquals("requires_payment_method", StripeViews.piStatus("DECLINED"));
        assertEquals(List.of("checkout.session.completed", "payment_intent.succeeded"), StripeViews.eventTypes("payment.approved", true));
        assertEquals(List.of("payment_intent.payment_failed", "checkout.session.expired"), StripeViews.eventTypes("payment.declined", true));
        assertEquals(List.of("checkout.session.expired"), StripeViews.eventTypes("payment.expired", false));
        assertEquals(List.of("checkout.session.expired", "payment_intent.canceled"), StripeViews.eventTypes("payment.cancelled", true));
        assertTrue(StripeViews.eventTypes("nope", true).isEmpty());
    }
    @Test void lastPaymentError() {
        var a = new StripeViews.Att("51", "declined", "visa", "9995", "none");
        assertEquals("insufficient_funds", StripeViews.lastError("DECLINED", a).get("decline_code"));
        assertEquals("card_declined", StripeViews.lastError("DECLINED", a).get("code"));
        assertEquals("expired_card", StripeViews.lastError("DECLINED", new StripeViews.Att("54", "declined", "visa", "0069", "none")).get("code"));
        assertEquals("payment_intent_authentication_failure", StripeViews.lastError("DECLINED", new StripeViews.Att("3F", "declined", "visa", "3155", "challenge_failed")).get("code"));
        assertNull(StripeViews.lastError("APPROVED", a)); assertNull(StripeViews.lastError("CREATED", null));
    }
}
