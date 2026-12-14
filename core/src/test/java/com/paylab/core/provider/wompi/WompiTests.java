package com.paylab.core.provider.wompi;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class WompiTests {
    // Vector oficial (docs.wompi.co widget-checkout-web): sk8-438k4-xmxm392-sn2m + 2490000 + COP + secreto -> 37c84077...
    @Test void integrityOfficialVector() {
        assertEquals("37c8407747e595535433ef8f6a811d853cd943046624a0ec04662b17bbf33bf5",
                WompiCrypto.integrity("sk8-438k4-xmxm392-sn2m", 2490000, "COP", null, "prod_integrity_Z5mMke9x0k8gpErbDqwrJXMqsI6SFli6"));
    }
    @Test void integrityWithExpirationInsertedBeforeSecret() {
        assertEquals(sha("REF1" + 1000 + "COP" + "2030-06-09T20:28:50.000Z" + "lab_integrity_x"),
                WompiCrypto.integrity("REF1", 1000, "COP", "2030-06-09T20:28:50.000Z", "lab_integrity_x"));
        assertNotEquals(WompiCrypto.integrity("REF1", 1000, "COP", null, "lab_integrity_x"),
                WompiCrypto.integrity("REF1", 1000, "COP", "2030-06-09T20:28:50.000Z", "lab_integrity_x"));
    }
    @Test void integrityDetectsAmountTampering() {
        assertNotEquals(WompiCrypto.integrity("A", 100, "COP", null, "s"), WompiCrypto.integrity("A", 101, "COP", null, "s"));
    }

    // Cadena oficial de la doc: id + status + amount_in_cents + timestamp + secreto (secreto de laboratorio).
    @Test void eventChecksumFollowsDocString() {
        Map<String, Object> tx = new LinkedHashMap<>();
        tx.put("id", "1234-1610641025-49201"); tx.put("status", "APPROVED"); tx.put("amount_in_cents", 4490000L);
        Map<String, Object> data = Map.of("transaction", tx);
        String c = WompiCrypto.eventChecksum(data, List.of("transaction.id", "transaction.status", "transaction.amount_in_cents"), 1530291411L, "lab_events_secret");
        assertEquals(sha("1234-1610641025-49201APPROVED44900001530291411lab_events_secret").toUpperCase(), c);
    }
    @Test void eventChecksumHonoursPropertyOrderFromTheEvent() {
        Map<String, Object> data = Map.of("transaction", Map.of("id", "X", "status", "DECLINED"));
        assertNotEquals(WompiCrypto.eventChecksum(data, List.of("transaction.id", "transaction.status"), 1L, "s"),
                WompiCrypto.eventChecksum(data, List.of("transaction.status", "transaction.id"), 1L, "s"));
    }
    @Test void eventChecksumRejectsBadPath() {
        assertThrows(IllegalArgumentException.class, () -> WompiCrypto.eventChecksum(Map.of("a", "b"), List.of("a.b.c"), 1L, "s"));
    }

    @Test void jwtRoundTripAndTamper() {
        byte[] k = "k".repeat(32).getBytes(StandardCharsets.UTF_8);
        String t = WompiCrypto.signJwt("{\"typ\":\"END_USER_POLICY\"}", k);
        assertTrue(t.startsWith("eyJhbGciOiJIUzI1NiJ9."), "cabecera igual a la de la doc oficial");
        assertEquals("{\"typ\":\"END_USER_POLICY\"}", WompiCrypto.verifyJwt(t, k));
        assertNull(WompiCrypto.verifyJwt(t, "z".repeat(32).getBytes(StandardCharsets.UTF_8)));
        String[] p = t.split("\\.");
        assertNull(WompiCrypto.verifyJwt(p[0] + "." + p[1] + "A." + p[2], k));
        assertNull(WompiCrypto.verifyJwt(p[0] + "." + p[1], k));
        assertNull(WompiCrypto.verifyJwt(null, k));
        assertNull(WompiCrypto.verifyJwt("eyJhbGciOiJub25lIn0." + p[1] + ".", k)); // alg none
    }

    @Test void statusMapping() {
        assertEquals("APPROVED", WompiViews.status("APPROVED"));
        assertEquals("DECLINED", WompiViews.status("DECLINED"));
        assertEquals("VOIDED", WompiViews.status("CANCELLED"));
        assertEquals("ERROR", WompiViews.status("EXPIRED"));
        assertEquals("ERROR", WompiViews.status("ERROR"));
        assertEquals("PENDING", WompiViews.status("CREATED"));
        assertEquals("PENDING", WompiViews.status("THREEDS_REQUIRED"));
        assertEquals("Fondos Insuficientes", WompiViews.message("DECLINED", "51"));
        assertNull(WompiViews.message("APPROVED", "00"));
    }

    @Test void keyFormats() {
        assertTrue(WompiAuth.PUB.matcher("pub_lab_" + "ab12cd34" + "0".repeat(24)).matches());
        assertTrue(WompiAuth.PRV.matcher("prv_lab_" + "ab12cd34" + "f".repeat(24)).matches());
        assertFalse(WompiAuth.PRV.matcher("pub_lab_" + "ab12cd34" + "f".repeat(24)).matches());
        assertFalse(WompiAuth.PUB.matcher("pub_test_" + "ab12cd34" + "0".repeat(24)).matches());
        assertFalse(WompiAuth.PUB.matcher("pub_lab_ab12cd34").matches());
    }

    @Test void txIdOpaqueAndShaped() {
        String a = WompiTransactions.newTxId(), b = WompiTransactions.newTxId();
        assertTrue(a.matches("\\d{5}-\\d{10}-\\d{5}"));
        assertNotEquals(a, b);
    }

    @Test void errorBodies() {
        assertEquals(Map.of("error", Map.of("type", "NOT_FOUND_ERROR", "reason", "Recurso no encontrado")), WompiError.notFound().body());
        assertEquals(401, WompiError.unauthorized().status);
        var e = WompiError.input(422, "reference", "x");
        assertEquals(Map.of("error", Map.of("type", "INPUT_VALIDATION_ERROR", "messages", Map.of("reference", List.of("x")))), e.body());
    }

    @Test void adapterPolicy() {
        var a = new WompiAdapter(new com.fasterxml.jackson.databind.ObjectMapper(), null, null);
        assertEquals("wompi", a.profile());
        assertArrayEquals(new long[]{1800, 9000, 75600}, a.retryBackoffSeconds());
        assertTrue(a.delivered(200)); assertFalse(a.delivered(201)); assertFalse(a.delivered(204)); assertFalse(a.delivered(409)); assertFalse(a.delivered(500));
    }

    private static String sha(String s) {
        try { return java.util.HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8))); }
        catch (Exception e) { throw new IllegalStateException(e); }
    }
}
