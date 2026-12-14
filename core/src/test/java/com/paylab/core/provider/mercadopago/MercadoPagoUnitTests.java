package com.paylab.core.provider.mercadopago;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.paylab.core.merchant.Merchant;
import java.math.BigDecimal;
import java.util.HashSet;
import java.util.Set;
import org.junit.jupiter.api.Test;

class MercadoPagoUnitTests {
    private static final String SECRET = "lab_whsec_0123456789abcdef";
    private static final String RID = "3f2c1a9e-7d41-4b57-9a0e-52c1a7c4d001";
    private static final ObjectMapper OM = new ObjectMapper();
    private static JsonNode j(String s) { try { return OM.readTree(s); } catch (Exception e) { throw new RuntimeException(e); } }
    private static final Merchant M = new Merchant("mer_mp_1", "x", null, "h", "http://merchantsim:9200/webhooks/mp1", "", "localhost,merchantsim", "mercadopago", "123456789", null);

    // Vectores calculados con un HMAC-SHA256 independiente (Python hmac) sobre el manifest de la doc.
    @Test void manifestAndVector() {
        assertEquals("id:12345678901;request-id:" + RID + ";ts:1742505638683;", MpSignature.manifest("12345678901", RID, "1742505638683"));
        assertEquals("62322b98e48ce77a9f75039bae9f671b1b40994736f3b3014d80c1166074cdfa", MpSignature.v1(SECRET, "12345678901", RID, "1742505638683"));
        assertEquals("34014215e68cd9b74c98ff3fadace9749a379f3694e9bac7b1c7295a208dc468", MpSignature.v1(SECRET, "12345678901", null, "1742505638683"));
        assertEquals("6588ffee28374369691f6bb9784207f9ea1d5f8d0b8727ce1269eb909c7e5563", MpSignature.v1(SECRET, "", "r1", "1742505638683"));
    }
    @Test void dataIdLowercased() {
        assertEquals("bac9ccddb7303f05433f50b64e0476f8d9b42bba5335a1159fe37fd2633b85ce", MpSignature.v1(SECRET, "ABC123", "r1", "1742505638683"));
        assertEquals("id:abc123;request-id:r1;ts:1;", MpSignature.manifest("ABC123", "r1", "1"));
    }
    @Test void verifyOkTamperedMalformedStale() {
        long now = 1742505638683L;
        String h = MpSignature.header(SECRET, "12345678901", RID, now);
        assertEquals(MpSignature.Result.OK, MpSignature.verify(SECRET, h, "12345678901", RID, now + 1000, 300_000));
        assertEquals(MpSignature.Result.BAD_SIGNATURE, MpSignature.verify(SECRET, h, "12345678902", RID, now, 300_000));
        assertEquals(MpSignature.Result.BAD_SIGNATURE, MpSignature.verify("otra_clave_secreta_xx", h, "12345678901", RID, now, 300_000));
        assertEquals(MpSignature.Result.BAD_SIGNATURE, MpSignature.verify(SECRET, h, "12345678901", "otro-request", now, 300_000));
        assertEquals(MpSignature.Result.MALFORMED, MpSignature.verify(SECRET, "v1=abc", "1", RID, now, 0));
        assertEquals(MpSignature.Result.MALFORMED, MpSignature.verify(SECRET, "ts=abc,v1=ff", "1", RID, now, 0));
        assertEquals(MpSignature.Result.MALFORMED, MpSignature.verify(SECRET, null, "1", RID, now, 0));
        assertEquals(MpSignature.Result.STALE, MpSignature.verify(SECRET, h, "12345678901", RID, now + 301_000, 300_000));
        assertEquals(MpSignature.Result.OK, MpSignature.verify(SECRET, h, "12345678901", RID, now + 86_400_000, 0)); // sin ventana, como el SDK
        // la unidad es milisegundos: un ts en segundos queda fuera de ventana
        assertEquals(MpSignature.Result.STALE, MpSignature.verify(SECRET, MpSignature.header(SECRET, "1", RID, now / 1000), "1", RID, now, 300_000));
    }
    @Test void headerParsing() {
        var p = MpSignature.parse("ts=1704908010, v1=618c85345248dd820d5fd456117c2ab2ef8eda45a0282ff693eac24131a5e839");
        assertEquals("1704908010", p.ts()); assertTrue(p.v1().startsWith("618c"));
        assertNull(MpSignature.parse("garbage"));
    }

    @Test void statusMapping() {
        assertEquals("accredited", MpStatus.map("APPROVED", "approved", "00", false).detail());
        assertEquals("cc_rejected_insufficient_amount", MpStatus.map("DECLINED", "declined", "51", false).detail());
        assertEquals("cc_rejected_bad_filled_date", MpStatus.map("DECLINED", "declined", "54", false).detail());
        assertEquals("cc_rejected_high_risk", MpStatus.map("DECLINED", "blocked", "FR", false).detail());
        assertEquals("cc_rejected_other_reason", MpStatus.map("DECLINED", "declined", "05", false).detail());
        assertEquals("rejected", MpStatus.map("DECLINED", "declined", "3F", false).status());
        assertEquals("pending_challenge", MpStatus.map("THREEDS_REQUIRED", "threeds_required", "1A", false).detail());
        assertEquals("expired", MpStatus.map("EXPIRED", null, null, false).detail());
        assertEquals("by_collector", MpStatus.map("CANCELLED", null, null, true).detail());
        assertEquals("by_payer", MpStatus.map("CANCELLED", null, null, false).detail());
        assertEquals("in_process", MpStatus.map("CREATED", "error", "91", false).status());
        assertEquals("pending_waiting_payment", MpStatus.map("CREATED", null, null, false).detail());
        assertEquals("master", MpStatus.methodId("mastercard"));
    }

    @Test void paymentIdsNumericNonSequential() {
        Set<Long> seen = new HashSet<>(); long prev = 0; int ascending = 0;
        for (int i = 0; i < 500; i++) {
            long id = MpPayments.randomId();
            assertTrue(id >= 10_000_000_000L && id < 100_000_000_000L);
            assertTrue(seen.add(id)); if (id == prev + 1) ascending++; prev = id;
        }
        assertEquals(0, ascending);
        assertEquals(11, Long.toString(MpPayments.randomId()).length());
    }

    @Test void moneyValidation() {
        assertEquals(new BigDecimal("24.50"), MercadoPagoUnitTests_money("\"24.50\""));
        assertEquals(new BigDecimal("100"), MercadoPagoUnitTests_money("100"));
        for (String bad : new String[]{"0", "-1", "\"abc\"", "1.234", "1000000", "null", "\"1e400\"", "true"})
            assertThrows(MpException.class, () -> MercadoPagoUnitTests_money(bad), bad);
    }
    private static BigDecimal MercadoPagoUnitTests_money(String lit) { return MpService.money(j("{\"v\":" + lit + "}").get("v"), "v", 1); }

    @Test void backUrlsOnlyRegisteredHosts() {
        assertEquals("https://merchantsim/ok", MpService.backUrl(M, j("{\"success\":\"https://merchantsim/ok\"}"), "success"));
        assertNull(MpService.backUrl(M, j("{}"), "failure"));
        for (String bad : new String[]{"https://evil.example/x", "https://merchantsim@evil.example/", "ftp://merchantsim/", "javascript:alert(1)", "//merchantsim/x"})
            assertThrows(MpException.class, () -> MpService.backUrl(M, j("{\"success\":\"" + bad + "\"}"), "success"), bad);
    }
    @Test void notificationUrlMustMatchRegisteredOrigin() {
        assertNotNull(MpService.notificationUrl(M, j("{\"notification_url\":\"http://merchantsim:9200/other\"}"), 4020, "e"));
        assertNull(MpService.notificationUrl(M, j("{}"), 4020, "e"));
        for (String bad : new String[]{"http://evil.example:9200/x", "http://merchantsim:9999/x", "https://merchantsim:9200/x"})
            assertThrows(MpException.class, () -> MpService.notificationUrl(M, j("{\"notification_url\":\"" + bad + "\"}"), 4020, "e"), bad);
        assertThrows(MpException.class, () -> MpService.notificationUrl(M, j("{\"notification_url\":\"http://merchantsim:9200/" + "a".repeat(260) + "\"}"), 4020, "e"));
    }

    @Test void authTokenFormats() {
        assertTrue(MpAuth.TOKEN.matcher("LAB-123456789-" + "a".repeat(32)).matches());
        assertFalse(MpAuth.TOKEN.matcher("APP_USR-123456789-" + "a".repeat(32)).matches());
        assertFalse(MpAuth.TOKEN.matcher("LAB-123-" + "a".repeat(32)).matches());
        assertTrue(MpAuth.PUBKEY.matcher("LAB-PUB-123456789-" + "0".repeat(32)).matches());
    }
    @Test void idempotencyAndReferenceFormats() {
        assertTrue(MpService.IDEM.matcher("9b2c1a7e-1111-4d2f-8a3b-0c5d6e7f8a9b").matches());
        assertFalse(MpService.IDEM.matcher("a b").matches());
        assertTrue(MpService.EXT_REF.matcher("MP0001_x-9").matches());
        assertFalse(MpService.EXT_REF.matcher("a".repeat(65)).matches());
        assertFalse(MpService.EXT_REF.matcher("a;b").matches());
    }
    @Test void errorShape() {
        var b = MpAdvice.body(401, "unauthorized", "Invalid access token", null);
        assertEquals(401, b.get("status")); assertEquals("unauthorized", b.get("error")); assertTrue(((java.util.List<?>) b.get("cause")).isEmpty());
        assertEquals(1, ((java.util.List<?>) MpAdvice.body(400, "bad_request", "x", 4292).get("cause")).size());
    }
    @Test void notificationIdStableNumeric() {
        assertEquals(MercadoPagoAdapter.notificationId("evt_1"), MercadoPagoAdapter.notificationId("evt_1"));
        assertNotEquals(MercadoPagoAdapter.notificationId("evt_1"), MercadoPagoAdapter.notificationId("evt_2"));
    }

    @Test void retryPolicyAndDelivered() {
        var a = new MercadoPagoAdapter(null, null);
        assertEquals("mercadopago", a.profile());
        long[] b = a.retryBackoffSeconds(); long acc = 0; long[] at = new long[b.length + 1];
        for (int i = 0; i < b.length; i++) { acc += b[i]; at[i + 1] = acc; }
        assertArrayEquals(new long[]{0, 900, 1800, 21_600, 172_800, 345_600}, at);   // 0 / 15 min / 30 min / 6 h / 48 h / 96 h
        assertTrue(a.delivered(200)); assertTrue(a.delivered(201));
        for (int c : new int[]{202, 204, 301, 400, 401, 409, 500, 503}) assertFalse(a.delivered(c), "" + c);
    }
}
