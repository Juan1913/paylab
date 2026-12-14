package com.paylab.core.provider.payu;

import com.paylab.core.merchant.Merchant;
import com.paylab.core.merchant.MerchantRepo;
import com.paylab.core.util.Crypto;
import java.util.Map;
import java.util.Optional;
import org.springframework.stereotype.Component;

/** Credenciales PayU de un comercio (merchantId/accountId/apiLogin/apiKey) y su busqueda. */
@Component
public class PayuMerchants {
    public record Cred(Merchant m, String merchantId, String accountId, String apiLogin, String apiKey, String hmacSecret) {
        public String hmacKey() { return hmacSecret == null || hmacSecret.isEmpty() ? apiKey : hmacSecret; }
    }
    /** apiKey de relleno para igualar el tiempo cuando el login no existe (comparacion constante, nunca coincide). */
    private static final String DUMMY = "lab_dummy_key_no_match_000000000000";
    private final MerchantRepo repo;
    public PayuMerchants(MerchantRepo repo) { this.repo = repo; }

    public static String idOf(String merchantId) { return "mer_payu_" + merchantId; }

    public Optional<Cred> byMerchantId(String merchantId) {
        if (merchantId == null || !merchantId.matches("\\d{1,12}")) return Optional.empty();
        return repo.find(idOf(merchantId)).filter(m -> PayuState.PROFILE.equals(m.profile())).map(this::cred)
                .filter(c -> merchantId.equals(c.merchantId()));
    }

    /** Autentica por apiLogin + apiKey; el tiempo de comparacion no depende de si el login existe. */
    public Optional<Cred> authenticate(String apiLogin, String apiKey) {
        if (apiLogin == null || apiKey == null || !apiLogin.matches("[A-Za-z0-9_]{12,32}") || !apiKey.matches("[A-Za-z0-9_]{6,32}")) {
            Crypto.ctEquals(DUMMY, apiKey == null ? "" : apiKey); return Optional.empty(); }
        Optional<Cred> c = repo.findByLookup(PayuState.PROFILE, apiLogin).map(this::cred);
        boolean ok = Crypto.ctEquals(c.map(Cred::apiKey).orElse(DUMMY), apiKey) && c.isPresent();
        return ok ? c : Optional.empty();
    }

    Cred cred(Merchant m) {
        Map<String, String> cfg = repo.config(m);
        return new Cred(m, cfg.get("merchant_id"), cfg.get("account_id"), cfg.get("api_login"), cfg.get("api_key"), cfg.get("hmac_secret"));
    }
}
