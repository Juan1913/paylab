package com.paylab.core.provider.placetopay;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.paylab.core.config.Props;
import com.paylab.core.merchant.Merchant;
import com.paylab.core.merchant.MerchantRepo;
import com.paylab.core.security.RateLimiter;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class PtpAuthTest {
    static final String LOGIN = "lab_ptp_login_1", SECRET = "lab_ptp_secret_0123456789abcdef";
    static final String JSON = "application/json";
    static final Instant NOW = Instant.parse("2026-12-14T15:00:00Z");
    PtpAuth auth; MerchantRepo repo; Map<String, String> cfg;

    @BeforeEach void setup() {
        repo = mock(MerchantRepo.class);
        Merchant m = new Merchant("mer_ptp_x", "n", null, null, "http://h/notify/1", "", "localhost", "placetopay", LOGIN, "");
        cfg = new java.util.HashMap<>(Map.of("secret_key", SECRET));
        when(repo.findByLookup("placetopay", LOGIN)).thenReturn(Optional.of(m));
        when(repo.findByLookup(eq("placetopay"), argThat(l -> !LOGIN.equals(l)))).thenReturn(Optional.empty());
        when(repo.config(m)).thenReturn(cfg);
        Props p = new Props("k", "x", "http://l", "http://a", 30, "X-Real-IP", 600, 20, 3, 20, 8, 3, "");
        auth = new PtpAuth(repo, new RateLimiter(), p, new ObjectMapper());
    }

    static String body(String login, String tran, String nonceB64, String seed) {
        return "{\"auth\":{\"login\":\"" + login + "\",\"tranKey\":\"" + tran + "\",\"nonce\":\"" + nonceB64 + "\",\"seed\":\"" + seed + "\"},\"x\":1}";
    }
    static String good(String rawNonce, String seed) {
        byte[] n = rawNonce.getBytes(StandardCharsets.UTF_8);
        return body(LOGIN, PtpSigner.tranKey(n, seed, SECRET), Base64.getEncoder().encodeToString(n), seed);
    }
    PtpAuth.Authed run(String ct, String b, String ip, Instant now) { return auth.authenticate(ct, b.getBytes(StandardCharsets.UTF_8), ip, now); }
    void expect(int code, Runnable r) {
        PtpException e = assertThrows(PtpException.class, r::run);
        assertEquals(401, e.http); assertEquals("FAILED", e.status.status()); assertEquals("401", e.status.reason());
        assertEquals("Authentication failed " + code, e.status.message());
    }

    @Test void validAuthPasses() {
        var a = run(JSON, good("n1", "2026-12-14T10:00:00-05:00"), "1.1.1.1", NOW);
        assertEquals("mer_ptp_x", a.merchant().id()); assertEquals(1, a.body().get("x").asInt());
    }
    @Test void code100WhenAuthMissing() { expect(100, () -> run(JSON, "{\"payment\":{}}", "1.1.1.2", NOW)); }
    @Test void code107WhenMalformedFields() {
        expect(107, () -> run(JSON, body(LOGIN, "t", "!!no-base64!!", "2026-12-14T10:00:00-05:00"), "1.1.1.3", NOW));
        expect(107, () -> run(JSON, "{\"auth\":{\"login\":\"" + LOGIN + "\",\"tranKey\":1,\"nonce\":\"YQ==\",\"seed\":\"s\"}}", "1.1.1.3", NOW));
        expect(107, () -> run(JSON, body(LOGIN, "t".repeat(65), "YQ==", "2026-12-14T10:00:00-05:00"), "1.1.1.3", NOW));
    }
    @Test void code101UnknownLogin() {
        expect(101, () -> run(JSON, body("lab_nobody", "x", "YQ==", "2026-12-14T10:00:00-05:00"), "1.1.1.4", NOW));
    }
    @Test void code102WrongTranKey() {
        expect(102, () -> run(JSON, body(LOGIN, "AAAA", "YQ==", "2026-12-14T10:00:00-05:00"), "1.1.1.5", NOW));
        // Un tranKey calculado con SHA-1 (SDK historico) NO se acepta.
        byte[] n = "n2".getBytes(StandardCharsets.UTF_8);
        expect(102, () -> run(JSON, body(LOGIN, PtpSigner.tranKeySha1(n, "2026-12-14T10:00:00-05:00", SECRET),
                Base64.getEncoder().encodeToString(n), "2026-12-14T10:00:00-05:00"), "1.1.1.5", NOW));
    }
    @Test void code103SeedOutsideWindowBothDirections() {
        expect(103, () -> run(JSON, good("old", "2026-12-14T09:54:00-05:00"), "1.1.1.6", NOW));  // hace 6 min
        expect(103, () -> run(JSON, good("fut", "2026-12-14T10:06:00-05:00"), "1.1.1.6", NOW));  // dentro de 6 min
        run(JSON, good("edge1", "2026-12-14T09:55:30-05:00"), "1.1.1.6", NOW);                     // hace 4:30: OK
        run(JSON, good("edge2", "2026-12-14T10:04:30-05:00"), "1.1.1.6", NOW);                     // en 4:30: OK
    }
    @Test void seedMalformedButSignedIs103() { expect(103, () -> run(JSON, good("bad", "ayer"), "1.1.1.7", NOW)); }
    @Test void nonceReplayRejectedWithinWindow() {
        String b = good("replay", "2026-12-14T10:00:00-05:00");
        run(JSON, b, "1.1.1.8", NOW);
        expect(102, () -> run(JSON, b, "1.1.1.8", NOW.plusSeconds(10)));
        // Mismo nonce con otro seed valido tambien es replay (el nonce es la identidad).
        expect(102, () -> run(JSON, good("replay", "2026-12-14T10:00:05-05:00"), "1.1.1.8", NOW.plusSeconds(10)));
        // Pasada la ventana (+margen) el seed original ya no es valido de todos modos (103).
        expect(103, () -> run(JSON, b, "1.1.1.8", NOW.plusSeconds(400)));
    }
    @Test void invalidAuthDoesNotPoisonNonceCache() {
        // Un atacante sin la clave no puede "quemar" un nonce: solo se registran nonces con tranKey valido.
        expect(102, () -> run(JSON, body(LOGIN, "AAAA", Base64.getEncoder().encodeToString("victim".getBytes()), "2026-12-14T10:00:00-05:00"), "9.9.9.9", NOW));
        run(JSON, good("victim", "2026-12-14T10:00:00-05:00"), "1.1.1.9", NOW);
    }
    @Test void code104InactiveSite() {
        cfg.put("active", "false");
        expect(104, () -> run(JSON, good("n104", "2026-12-14T10:00:00-05:00"), "1.1.1.10", NOW));
    }
    @Test void contentTypeRequired() {
        PtpException e = assertThrows(PtpException.class, () -> run(null, good("ct", "2026-12-14T10:00:00-05:00"), "1.1.1.11", NOW));
        assertEquals("Malformed authentication", e.status.message());
        assertThrows(PtpException.class, () -> run("text/plain", good("ct", "2026-12-14T10:00:00-05:00"), "1.1.1.11", NOW));
    }
    @Test void duplicateAuthKeysRejected() {
        String b = good("dup", "2026-12-14T10:00:00-05:00");
        String dup = b.substring(0, b.length() - 1) + ",\"auth\":{}}";
        assertThrows(PtpException.class, () -> run(JSON, dup, "1.1.1.12", NOW));
    }
    @Test void bruteForceFromOneIpGetsBlocked() {
        PtpException last = null;
        for (int i = 0; i < 12; i++) {
            try { run(JSON, body(LOGIN, "AAAA", "YQ==", "2026-12-14T10:00:00-05:00"), "6.6.6.6", NOW); }
            catch (PtpException e) { last = e; }
        }
        assertEquals(429, last.http);
    }
    @Test void errorsNeverEchoSecrets() {
        PtpException e = assertThrows(PtpException.class, () -> run(JSON, body(LOGIN, "AAAA", "YQ==", "2026-12-14T10:00:00-05:00"), "1.1.1.13", NOW));
        assertFalse(e.status.toMap().toString().contains(SECRET));
    }
}
