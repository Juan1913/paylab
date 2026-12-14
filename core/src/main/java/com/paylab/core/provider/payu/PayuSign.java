package com.paylab.core.provider.payu;

import com.paylab.core.util.Crypto;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * Firmas de PayU Latam (funciones puras; sin Spring para poder probarlas con vectores oficiales).
 * Fuentes (ver docs/providers/payu.md, "Cierre de puntos abiertos"):
 *  - formulario:    ApiKey~merchantId~referenceCode~amount~currency[~paymentMethods~iin~pseBanks]
 *  - respuesta:     ApiKey~merchantId~referenceCode~new_value~currency~transactionState   (new_value: half-even a 1 decimal)
 *  - confirmacion:  ApiKey~merchant_id~reference_sale~new_value~currency~state_pol        (new_value: 1 decimal si el 2o es 0, si no 2)
 *  - Payments API:  ApiKey~merchantId~referenceCode~TX_VALUE~currency                     (ver {@link #paymentsMessages})
 */
public final class PayuSign {
    private PayuSign() {}

    /** Algoritmos documentados para {@code algorithmSignature}. SHA = SHA-1 (la doc dice "SHA"/"SHA1"). */
    public enum Algo {
        MD5, SHA, SHA256, HMAC_SHA256;
        public static Algo parse(String s) {
            if (s == null || s.isBlank()) return MD5; // decision de laboratorio: por defecto MD5 (el formulario lo trata como opcional)
            return switch (s.trim().toUpperCase(Locale.ROOT)) {
                case "MD5" -> MD5; case "SHA", "SHA1" -> SHA; case "SHA256" -> SHA256;
                case "HMAC-SHA256", "HMAC_SHA256" -> HMAC_SHA256; default -> null; };
        }
        public String label() { return this == HMAC_SHA256 ? "HMAC-SHA256" : name(); }
    }

    /** Resumen hex minuscula. {@code hmacKey} solo se usa en HMAC-SHA256 (la doc: la apiKey u otra clave secreta). */
    public static String digest(Algo a, String msg, String hmacKey) {
        try {
            byte[] in = msg.getBytes(StandardCharsets.UTF_8);
            return switch (a) {
                case MD5 -> Crypto.hex(MessageDigest.getInstance("MD5").digest(in));
                case SHA -> Crypto.hex(MessageDigest.getInstance("SHA-1").digest(in));
                case SHA256 -> Crypto.hex(MessageDigest.getInstance("SHA-256").digest(in));
                case HMAC_SHA256 -> { Mac m = Mac.getInstance("HmacSHA256");
                    m.init(new SecretKeySpec(hmacKey.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
                    yield Crypto.hex(m.doFinal(in)); }
            };
        } catch (Exception e) { throw new IllegalStateException(e); }
    }

    /** Compara en tiempo constante contra todos los candidatos (sin salida anticipada). */
    public static boolean matchesAny(Algo a, List<String> messages, String hmacKey, String received) {
        if (received == null) return false;
        String r = received.trim().toLowerCase(Locale.ROOT);
        boolean ok = false;
        for (String m : messages) ok |= MessageDigest.isEqual(digest(a, m, hmacKey).getBytes(StandardCharsets.UTF_8), r.getBytes(StandardCharsets.UTF_8));
        return ok;
    }

    // ---- WebCheckout: formulario ----
    /**
     * Mensajes candidatos. {@code amount} se firma TAL COMO SE ENVIA (el vector oficial 20000 / 3 lo confirma; ver ficha).
     * Con paymentMethods/iin/pseBanks la doc dice "anexalos en este orden": ambiguo si se anexan solo los presentes o los tres;
     * decision de laboratorio: se aceptan ambas variantes (ambas dependen de la ApiKey).
     */
    public static List<String> formMessages(String apiKey, String merchantId, String referenceCode, String amount, String currency,
                                            String paymentMethods, String iin, String pseBanks) {
        String base = String.join("~", apiKey, merchantId, referenceCode, amount, currency);
        List<String> out = new ArrayList<>(); out.add(base);
        boolean pm = notEmpty(paymentMethods), in = notEmpty(iin), pb = notEmpty(pseBanks);
        if (pm || in || pb) {
            out.clear();
            out.add(base + "~" + nz(paymentMethods) + "~" + nz(iin) + "~" + nz(pseBanks));
            StringBuilder sb = new StringBuilder(base);
            if (pm) sb.append('~').append(paymentMethods);
            if (in) sb.append('~').append(iin);
            if (pb) sb.append('~').append(pseBanks);
            if (!out.contains(sb.toString())) out.add(sb.toString());
        }
        return out;
    }

    // ---- Pagina de respuesta ----
    /** TX_VALUE -> new_value: redondeo half-even (bancario) a UN decimal, sobre el decimal exacto (no double). */
    public static String responseValue(BigDecimal txValue) { return txValue.setScale(1, RoundingMode.HALF_EVEN).toPlainString(); }

    public static String responseMessage(String apiKey, String merchantId, String referenceCode, BigDecimal txValue, String currency, int transactionState) {
        return String.join("~", apiKey, merchantId, referenceCode, responseValue(txValue), currency, String.valueOf(transactionState));
    }

    // ---- Pagina de confirmacion ----
    /** value -> new_value: 1 decimal si el segundo decimal es cero (150.00 -> 150.0), si no 2 decimales (150.26 -> 150.26). */
    public static String confirmationValue(BigDecimal value) {
        BigDecimal v = value.setScale(2, RoundingMode.HALF_EVEN);
        boolean secondZero = v.movePointRight(2).abs().remainder(BigDecimal.TEN).signum() == 0;
        return (secondZero ? v.setScale(1, RoundingMode.UNNECESSARY) : v).toPlainString();
    }

    public static String confirmationMessage(String apiKey, String merchantId, String referenceSale, BigDecimal value, String currency, int statePol) {
        return String.join("~", apiKey, merchantId, referenceSale, confirmationValue(value), currency, String.valueOf(statePol));
    }

    // ---- Payments API 4.0 ----
    /**
     * Mensajes candidatos para {@code transaction.order.signature}: ApiKey~merchantId~referenceCode~TX_VALUE~currency.
     * Evidencia primaria: vector del ejemplo oficial (65000 COP, ref PRODUCT_TEST_2021-06-23T19:59:43.229Z -> MD5 1d6c33ae...)
     * firma con el valor entero sin decimales; el SDK PHP oficial redondea half-even a 0 decimales; el SDK Java oficial usa
     * el patron "###.00". Los SDK discrepan en el formato, asi que se aceptan las representaciones EXACTAS del mismo valor
     * (entero, x.0, x.00); un valor con centavos solo admite su forma con 1 o 2 decimales (nunca redondeado).
     */
    public static List<String> paymentsMessages(String apiKey, String merchantId, String referenceCode, BigDecimal txValue, String currency) {
        Set<String> forms = new LinkedHashSet<>();
        BigDecimal v = txValue.stripTrailingZeros();
        if (v.scale() <= 0) {
            forms.add(v.setScale(0).toPlainString()); forms.add(v.setScale(1).toPlainString()); forms.add(v.setScale(2).toPlainString());
        } else {
            forms.add(v.setScale(Math.max(1, v.scale())).toPlainString()); forms.add(v.setScale(2).toPlainString());
        }
        List<String> out = new ArrayList<>();
        for (String f : forms) out.add(String.join("~", apiKey, merchantId, referenceCode, f, currency));
        return out;
    }

    /** Selecciona el algoritmo por la longitud hex (32 MD5, 40 SHA-1, 64 SHA-256) para Payments API. */
    public static Algo algoByLength(String sig) {
        if (sig == null) return null;
        return switch (sig.length()) { case 32 -> Algo.MD5; case 40 -> Algo.SHA; case 64 -> Algo.SHA256; default -> null; };
    }

    private static boolean notEmpty(String s) { return s != null && !s.isEmpty(); }
    private static String nz(String s) { return s == null ? "" : s; }
}
