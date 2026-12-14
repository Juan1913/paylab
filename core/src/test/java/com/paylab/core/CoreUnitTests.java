package com.paylab.core;

import static org.junit.jupiter.api.Assertions.*;

import com.paylab.core.config.Props;
import com.paylab.core.util.Crypto;
import com.paylab.core.util.Luhn;
import com.paylab.core.vault.Vault;
import java.util.Base64;
import org.junit.jupiter.api.Test;

class CoreUnitTests {
    private static Props props() {
        String k = Base64.getEncoder().encodeToString(new byte[32]);
        return new Props(k, "x", "http://localhost:8080", "http://a", 30, "X-Real-IP", 120, 20, 3, 20, 8, 3, "");
    }
    @Test void luhn() {
        assertTrue(Luhn.valid("4242424242424242")); assertFalse(Luhn.valid("4242424242424241"));
        assertFalse(Luhn.valid("abc")); assertEquals("visa", Luhn.brand("4242424242424242"));
    }
    @Test void vaultRoundTripAndNondeterministic() {
        Vault v = new Vault(props()); String a = v.encrypt("4242424242424242"), b = v.encrypt("4242424242424242");
        assertNotEquals(a, b); assertEquals("4242424242424242", v.decrypt(a));
        assertFalse(a.contains("4242")); assertEquals(v.fingerprint("4242424242424242"), v.fingerprint("4242424242424242"));
    }
    @Test void vaultDetectsTampering() {
        Vault v = new Vault(props()); byte[] raw = Base64.getDecoder().decode(v.encrypt("secret")); raw[raw.length - 1] ^= 1;
        assertThrows(IllegalStateException.class, () -> v.decrypt(Base64.getEncoder().encodeToString(raw)));
    }
    @Test void idsAreOpaqueAndUnique() {
        String a = Crypto.id("ses_"), b = Crypto.id("ses_");
        assertNotEquals(a, b); assertEquals(30, a.length()); assertTrue(a.matches("ses_[a-z2-7]{26}"));
    }
    @Test void hmacKnownVector() {
        // RFC 4231 caso 2
        assertEquals("5bdcc146bf60754e6a042426089575c75a003f089d2739839dec58b964ec3843",
                Crypto.hmacHex("Jefe".getBytes(), "what do ya want for nothing?"));
    }
    @Test void logsMaskOneTimeTokensInPaths() {
        String tok = "a".repeat(64);
        assertEquals("/transbank/x/transactions/<token>/refunds",
                com.paylab.core.security.LabRequestFilter.maskTokens("/transbank/x/transactions/" + tok + "/refunds"));
        assertEquals("/checkout/ses_abc", com.paylab.core.security.LabRequestFilter.maskTokens("/checkout/ses_abc"));
    }
    @Test void runtimeLimitsOverrideEnvAndReset() {
        var p = new com.paylab.core.config.Props("k", "c", "http://x", "http://a", 30, "X-Real-IP", 600, 20, 5, 20, 8, 10, "t");
        try {
            assertEquals(600, p.apiPerMin());
            com.paylab.core.config.RuntimeLimits.setApi(5000);
            assertEquals(5000, p.apiPerMin());
            assertEquals(600, p.apiPerMinEnv());
            assertEquals(20, p.checkoutPerMin());
            assertThrows(IllegalArgumentException.class, () -> com.paylab.core.config.RuntimeLimits.setApi(-1));
            assertThrows(IllegalArgumentException.class, () -> com.paylab.core.config.RuntimeLimits.setApi(2_000_000));
        } finally {
            com.paylab.core.config.RuntimeLimits.reset();
        }
        assertEquals(600, p.apiPerMin());
    }
}
