package com.paylab.core.provider.wompi;

import jakarta.servlet.http.HttpServletRequest;
import java.net.URI;
import java.time.Instant;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;
import com.paylab.core.obs.Events;
import com.paylab.core.util.Crypto;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

/**
 * Web Checkout: GET /wompi/p/ (equivale a https://checkout.wompi.co/p/). Parametros (doc oficial): public-key, currency, amount-in-cents,
 * reference, signature:integrity (requeridos); redirect-url, expiration-time, customer-data:email (opcionales). Verifica la firma de
 * integridad y redirige (302) a la pagina de pago alojada del nucleo. Al terminar vuelve a redirect-url con ?id=<transaccion>.
 * El widget JS (widget.js) no se emula: el lab no sirve scripts (CSP default-src 'none').
 */
@RestController
public class WompiCheckoutController {
    private static final Pattern REFERENCE = Pattern.compile("[A-Za-z0-9_-]{1,255}");
    private final WompiAuth auth; private final WompiTransactions tx;
    public WompiCheckoutController(WompiAuth a, WompiTransactions t) { auth = a; tx = t; }

    @GetMapping({"/wompi/p", "/wompi/p/"})
    ResponseEntity<?> start(HttpServletRequest req, @RequestParam Map<String, String> p) {
        var c = auth.publicKey(req, p.get("public-key"));
        String reference = p.get("reference"), sig = p.get("signature:integrity"), exp = p.get("expiration-time");
        if (reference == null || !REFERENCE.matcher(reference).matches()) throw WompiError.input(422, "reference", "Referencia invalida");
        if (!"COP".equals(p.get("currency"))) throw WompiError.input(422, "currency", "Solo se admite COP");
        String a = p.get("amount-in-cents");
        if (a == null || !a.matches("[1-9][0-9]{0,7}")) throw WompiError.input(422, "amount-in-cents", "Monto invalido");
        if (sig == null || !sig.matches("[0-9a-fA-F]{64}")) throw WompiError.input(422, "signature:integrity", "Firma requerida");
        if (exp != null) {
            try { if (!Instant.parse(exp).isAfter(Instant.now())) throw new IllegalArgumentException(); }
            catch (Exception e) { throw WompiError.input(422, "expiration-time", "ISO 8601 UTC futuro"); }
        }
        long amount = Long.parseLong(a);
        String expected = WompiCrypto.integrity(reference, amount, "COP", exp, c.cfg().get("integrity_secret"));
        if (!Crypto.ctEquals(expected, sig.toLowerCase(Locale.ROOT))) {
            Events.log("wompi_integrity_rejected", "merchant_id", c.merchant().id(), "amount", amount);
            throw WompiError.input(422, "signature:integrity", "La firma de integridad no coincide");
        }
        String email = p.get("customer-data:email");
        if (email != null && (email.length() > 254 || !email.matches("[^@\\s]{1,64}@[^@\\s]{1,190}\\.[^@\\s]{2,}"))) email = null;
        String url = tx.openCheckout(c.merchant(), reference, amount, email, p.get("redirect-url"));
        Events.log("wompi_checkout_started", "merchant_id", c.merchant().id());
        return ResponseEntity.status(302).header(HttpHeaders.LOCATION, URI.create(url).toString()).build();
    }
}
