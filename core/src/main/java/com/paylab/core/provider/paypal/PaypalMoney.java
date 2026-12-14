package com.paylab.core.provider.paypal;

import com.fasterxml.jackson.databind.JsonNode;
import java.math.BigDecimal;
import java.util.Set;
import java.util.regex.Pattern;

/** Validacion estricta de amount: value DECIMAL en string, currency_code soportada por el nucleo y por PayPal. */
public final class PaypalMoney {
    /** Intersecta las monedas del nucleo (COP, USD, CLP, MXN, BRL, ARS, PEN) con las que PayPal soporta (USD, MXN, BRL). */
    public static final Set<String> CURRENCIES = Set.of("USD", "MXN", "BRL");
    private static final Pattern VALUE = Pattern.compile("^(0|[1-9][0-9]{0,8})(\\.[0-9]+)?$");
    public static final long MAX_MINOR = 99_999_999L; // limite del nucleo (unidades menores)
    private PaypalMoney() {}

    public static String currency(JsonNode amount, String path) {
        JsonNode c = amount.get("currency_code");
        if (c == null || c.isNull()) throw PaypalException.invalid(path + "/currency_code", "MISSING_REQUIRED_PARAMETER", "A required field / parameter is missing.");
        if (!c.isTextual() || !c.asText().matches("[A-Z]{3}"))
            throw PaypalException.invalid(path + "/currency_code", "INVALID_PARAMETER_SYNTAX", "The value of a field does not conform to the expected format.");
        if (!CURRENCIES.contains(c.asText()))
            throw PaypalException.unprocessable(path + "/currency_code", "CURRENCY_NOT_SUPPORTED", "Currency is not supported.");
        return c.asText();
    }

    /** Devuelve unidades menores (centavos). */
    public static long minor(JsonNode amount, String path) {
        JsonNode v = amount.get("value");
        if (v == null || v.isNull()) throw PaypalException.invalid(path + "/value", "MISSING_REQUIRED_PARAMETER", "A required field / parameter is missing.");
        if (!v.isTextual()) throw PaypalException.invalid(path + "/value", "INVALID_PARAMETER_SYNTAX", "The value of a field does not conform to the expected format; value must be a string.");
        return minor(v.asText(), path + "/value");
    }

    public static long minor(String s, String field) {
        if (!VALUE.matcher(s).matches())
            throw PaypalException.invalid(field, "INVALID_PARAMETER_SYNTAX", "The value of a field does not conform to the expected format.");
        BigDecimal d = new BigDecimal(s);
        if (d.scale() > 2) throw PaypalException.unprocessable(field, "DECIMAL_PRECISION", "The value of the field has more decimal places than the currency allows.");
        long m = d.movePointRight(2).longValueExact();
        if (m < 1) throw PaypalException.invalid(field, "INVALID_PARAMETER_VALUE", "The value of a field is invalid; must be greater than zero.");
        if (m > MAX_MINOR) throw PaypalException.unprocessable(field, "AMOUNT_TOO_LARGE", "Amount exceeds the lab maximum (999999.99).");
        return m;
    }

    public static String fmt(long minor) { return BigDecimal.valueOf(minor, 2).toPlainString(); }

    /** Si hay breakdown, el total debe cuadrar: item_total + shipping + handling + tax_total + insurance - shipping_discount - discount. */
    public static void checkBreakdown(JsonNode amount, String currency, long total, String path) {
        JsonNode b = amount.get("breakdown");
        if (b == null || b.isNull()) return;
        if (!b.isObject()) throw PaypalException.invalid(path + "/breakdown", "INVALID_PARAMETER_SYNTAX", "The value of a field does not conform to the expected format.");
        long sum = 0;
        for (String k : new String[]{"item_total", "shipping", "handling", "tax_total", "insurance", "shipping_discount", "discount"}) {
            JsonNode n = b.get(k);
            if (n == null || n.isNull()) continue;
            if (!n.isObject() || !currency.equals(n.path("currency_code").asText()))
                throw PaypalException.unprocessable(path + "/breakdown/" + k, "CURRENCY_MISMATCH", "Currency of the breakdown element must match the amount currency.");
            long mm = minorAllowZero(n.path("value"), path + "/breakdown/" + k + "/value");
            sum += (k.equals("shipping_discount") || k.equals("discount")) ? -mm : mm;
        }
        if (sum != total) throw PaypalException.unprocessable(path, "AMOUNT_MISMATCH", "Should equal item_total + tax_total + shipping + handling + insurance - shipping_discount - discount.");
    }
    private static long minorAllowZero(JsonNode v, String field) {
        if (!v.isTextual() || !VALUE.matcher(v.asText()).matches())
            throw PaypalException.invalid(field, "INVALID_PARAMETER_SYNTAX", "The value of a field does not conform to the expected format.");
        BigDecimal d = new BigDecimal(v.asText());
        if (d.scale() > 2) throw PaypalException.unprocessable(field, "DECIMAL_PRECISION", "The value of the field has more decimal places than the currency allows.");
        return d.movePointRight(2).longValueExact();
    }
}
