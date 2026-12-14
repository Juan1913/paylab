package com.paylab.core.provider.placetopay;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.Set;
import org.junit.jupiter.api.Test;

class PtpSignerTest {
    // --- Vectores OFICIALES del SDK dnetix/redirection (tests/Functionality/AuthenticationTest.php y tests/Messages/NotificationTest.php).
    // El SDK usa SHA-1 por defecto: reproducen la ESTRUCTURA de la formula (nonce crudo + seed + secreto, digest crudo -> Base64;
    // firma = hex minuscula). La variante SHA-256 de la doc oficial cambia solo el hash.
    @Test void sdkAuthVectorSha1() {
        byte[] nonce = "ifYEPnAcJbpDVR1t".getBytes(StandardCharsets.UTF_8);
        assertEquals("aWZZRVBuQWNKYnBEVlIxdA==", java.util.Base64.getEncoder().encodeToString(nonce));
        assertEquals("Xi5xrRwrqPU21WE2JI4hyMaCvQ8=", PtpSigner.tranKeySha1(nonce, "2016-10-26T21:37:00+00:00", "ABCD1234"));
    }
    @Test void sdkNotificationVectorsSha1HexLowercase() {
        assertEquals("8fb4beea130ab3e75a1de956bd0213892e0f6839",
                PtpSigner.notificationSignatureSha1("83", "APPROVED", "2016-10-10T16:39:57-05:00", "024h1IlD"));
        assertEquals("554fa6c36bd5d1376b192b8bc3a1e3dd9a01e448",
                PtpSigner.notificationSignatureSha1("126", "REJECTED", "2016-10-12T01:44:37-05:00", "024h1IlD"));
    }
    // --- SHA-256 (doc oficial): vectores calculados de forma independiente con Python (hashlib).
    @Test void tranKeySha256() {
        assertEquals("NDlpEEAIe8sbKZ6mGWQrZwbyBB62J1LcyP/a/o7LRqY=",
                PtpSigner.tranKey("ifYEPnAcJbpDVR1t".getBytes(StandardCharsets.UTF_8), "2016-10-26T21:37:00+00:00", "ABCD1234"));
        assertEquals("xcVNIptD13PulT+9MJy0/8PcyBEOpfwMWgqSTQ5n2co=",
                PtpSigner.tranKey("927342197".getBytes(StandardCharsets.UTF_8), "2023-06-21T09:56:06-05:00", "lab_secret"));
    }
    @Test void notificationSignatureSha256PrefixedHex() {
        assertEquals("sha256:1a0d78ea2fcc656c718d7fa3dc13d1aef9faea442017b20c705319cb33933454",
                PtpSigner.notificationSignature(83, "APPROVED", "2016-10-10T16:39:57-05:00", "024h1IlD"));
    }
    @Test void requestIdsAreLargeNonSequentialAndJsonSafe() {
        Set<Long> seen = new HashSet<>(); long prev = 0; int ascending = 0;
        for (int i = 0; i < 2000; i++) {
            long id = PtpSigner.randomId();
            assertTrue(id >= 1_000_000_000_000L && id < (1L << 53), "rango seguro para JSON/JS");
            assertTrue(seen.add(id)); if (id == prev + 1) ascending++; prev = id;
        }
        assertEquals(0, ascending);
    }
}
