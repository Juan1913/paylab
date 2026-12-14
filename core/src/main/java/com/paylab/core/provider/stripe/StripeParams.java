package com.paylab.core.provider.stripe;

import com.paylab.core.merchant.Merchant;
import java.net.URI;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Pattern;

/** Validacion estricta de POST /v1/checkout/sessions (solo modo payment, pagina alojada, line_items con price_data). */
public final class StripeParams {
    public record Item(String name, String description, long unitAmount, long quantity) {}
    public record Parsed(String currency, long amount, List<Item> items, String successRaw, String cancelUrl, String clientRef,
                         Map<String, String> metadata, String email, long expiresAt, String locale, String threeDs) {}

    static final Set<String> CURRENCIES = Set.of("cop", "usd", "clp", "mxn", "brl", "ars", "pen"); // = SessionService.CURRENCIES
    public static final String PLACEHOLDER = "{CHECKOUT_SESSION_ID}";
    static final long MAX_AMOUNT = 99_999_999L;
    private static final Set<String> TOP = Set.of("mode", "line_items", "success_url", "cancel_url", "client_reference_id", "expires_at",
            "metadata", "customer_email", "ui_mode", "payment_method_types", "payment_method_options", "locale");
    private static final Pattern CLIENT_REF = Pattern.compile("[A-Za-z0-9_-]{1,200}");
    private static final Pattern EMAIL = Pattern.compile("[^@\\s]{1,64}@[^@\\s]{1,255}");
    private StripeParams() {}

    @SuppressWarnings("unchecked")
    public static Parsed parse(Map<String, Object> p, Merchant m, long now) {
        for (String k : p.keySet()) if (!TOP.contains(k)) throw StripeError.unknownParam(k);
        String mode = str(p, "mode");
        if (mode == null) throw StripeError.missing("mode");
        if (!mode.equals("payment")) {
            if (mode.equals("setup") || mode.equals("subscription"))
                throw StripeError.invalid("Invalid mode: this lab only supports mode=payment.", "mode");
            throw StripeError.invalid("Invalid mode: must be one of payment, setup, or subscription", "mode");
        }
        String ui = str(p, "ui_mode");
        if (ui != null && !ui.equals("hosted_page") && !ui.equals("hosted")) throw StripeError.invalid("Invalid ui_mode: this lab only supports hosted_page.", "ui_mode");

        Object li = p.get("line_items");
        if (li == null) throw StripeError.missing("line_items");
        if (!(li instanceof Map)) throw StripeError.invalid("Invalid array", "line_items");
        TreeMap<Integer, Object> idx = new TreeMap<>();
        for (var e : ((Map<String, Object>) li).entrySet()) {
            if (!e.getKey().matches("\\d{1,3}")) throw StripeError.invalid("Invalid array", "line_items");
            idx.put(Integer.parseInt(e.getKey()), e.getValue());
        }
        if (idx.isEmpty()) throw StripeError.missing("line_items");
        if (idx.size() > 100) throw StripeError.invalid("You can pass at most 100 line_items.", "line_items");
        List<Item> items = new ArrayList<>(); String currency = null; long total = 0;
        for (var e : idx.entrySet()) {
            String path = "line_items[" + e.getKey() + "]";
            if (!(e.getValue() instanceof Map)) throw StripeError.invalid("Invalid object", path);
            Map<String, Object> it = (Map<String, Object>) e.getValue();
            for (String k : it.keySet()) {
                if (k.equals("price")) throw StripeError.invalid("resource_missing", "No such price: '" + StripeError.safe(String.valueOf(it.get(k))) + "'. This lab only supports price_data.", path + "[price]");
                if (!k.equals("price_data") && !k.equals("quantity")) throw StripeError.unknownParam(path + "[" + k + "]");
            }
            if (!(it.get("price_data") instanceof Map)) throw StripeError.missing(path + "[price_data]");
            if (str(it, "quantity") == null) throw StripeError.missing(path + "[quantity]");
            long qty = intParam(it.get("quantity"), path + "[quantity]", 1, 999_999);
            Map<String, Object> pd = (Map<String, Object>) it.get("price_data");
            for (String k : pd.keySet()) if (!Set.of("currency", "unit_amount", "product_data").contains(k)) throw StripeError.unknownParam(path + "[price_data][" + k + "]");
            String cur = str(pd, "currency");
            if (cur == null) throw StripeError.missing(path + "[price_data][currency]");
            cur = cur.toLowerCase(java.util.Locale.ROOT);
            if (!CURRENCIES.contains(cur)) throw StripeError.invalid("Invalid currency: " + StripeError.safe(cur) + ". This lab supports: " + String.join(", ", new java.util.TreeSet<>(CURRENCIES)) + ".", path + "[price_data][currency]");
            if (currency != null && !currency.equals(cur))
                throw StripeError.invalid("You cannot combine currencies on a single checkout session. Checkout Session currency: " + currency + ". Line item currency: " + cur + ".", path + "[price_data][currency]");
            currency = cur;
            if (str(pd, "unit_amount") == null) throw StripeError.missing(path + "[price_data][unit_amount]");
            long unit = intParam(pd.get("unit_amount"), path + "[price_data][unit_amount]", 0, MAX_AMOUNT);
            if (!(pd.get("product_data") instanceof Map)) throw StripeError.missing(path + "[price_data][product_data]");
            Map<String, Object> prod = (Map<String, Object>) pd.get("product_data");
            for (String k : prod.keySet()) if (!k.equals("name") && !k.equals("description")) throw StripeError.unknownParam(path + "[price_data][product_data][" + k + "]");
            String name = str(prod, "name");
            if (name == null) throw StripeError.missing(path + "[price_data][product_data][name]");
            if (name.isBlank() || name.length() > 250) throw StripeError.invalid("Invalid string: name must be 1 to 250 characters.", path + "[price_data][product_data][name]");
            String desc = str(prod, "description");
            if (desc != null && desc.length() > 1000) throw StripeError.invalid("Invalid string: description must be at most 1000 characters.", path + "[price_data][product_data][description]");
            if (unit > 0 && qty > MAX_AMOUNT / unit) throw tooLarge();
            total += unit * qty;
            if (total > MAX_AMOUNT) throw tooLarge();
            items.add(new Item(name, desc, unit, qty));
        }
        if (total < 1) throw new StripeError(400, "invalid_request_error", "amount_too_small", "The Checkout Session's total amount due must be greater than zero.", null);

        String success = str(p, "success_url");
        if (success == null || success.isEmpty()) throw StripeError.missing("success_url");
        String cancel = str(p, "cancel_url");
        checkUrl(m, success.replace(PLACEHOLDER, "cs_test_x"), "success_url");
        if (cancel != null && !cancel.isEmpty()) checkUrl(m, cancel, "cancel_url"); else cancel = null;

        String ref = str(p, "client_reference_id");
        if (ref != null && !CLIENT_REF.matcher(ref).matches()) throw StripeError.invalid("Invalid client_reference_id: up to 200 characters, only letters, digits, '-' and '_'.", "client_reference_id");
        String email = str(p, "customer_email");
        if (email != null && (email.length() > 800 || !EMAIL.matcher(email).matches())) throw StripeError.invalid("email_invalid", "Invalid email address: " + StripeError.safe(email), "customer_email");

        long expires = now + 24 * 3600;
        if (p.get("expires_at") != null) {
            expires = intParam(p.get("expires_at"), "expires_at", 0, Long.MAX_VALUE / 2);
            if (expires < now + 1800) throw StripeError.invalid("The `expires_at` timestamp must be at least 30 minutes after the Checkout Session is created.", "expires_at");
            if (expires > now + 24 * 3600) throw StripeError.invalid("The `expires_at` timestamp can be at most 24 hours after the Checkout Session is created.", "expires_at");
        }
        Map<String, String> meta = new LinkedHashMap<>();
        if (p.get("metadata") != null) {
            if (!(p.get("metadata") instanceof Map)) throw StripeError.invalid("Invalid object", "metadata");
            for (var e : ((Map<String, Object>) p.get("metadata")).entrySet()) {
                if (!(e.getValue() instanceof String v)) throw StripeError.invalid("Invalid string", "metadata[" + StripeError.safe(e.getKey()) + "]");
                if (e.getKey().length() > 40) throw StripeError.invalid("Metadata key names can be at most 40 characters.", "metadata");
                if (v.length() > 500) throw StripeError.invalid("Metadata values can be at most 500 characters.", "metadata[" + StripeError.safe(e.getKey()) + "]");
                if (!v.isEmpty()) meta.put(e.getKey(), v);
            }
            if (meta.size() > 50) throw StripeError.invalid("Metadata can have at most 50 keys.", "metadata");
        }
        Object pmt = p.get("payment_method_types");
        if (pmt != null) {
            if (!(pmt instanceof Map<?, ?> mm) || mm.isEmpty()) throw StripeError.invalid("Invalid array", "payment_method_types");
            for (Object v : mm.values()) if (!"card".equals(v)) throw StripeError.invalid("Invalid payment_method_types: this lab only supports card.", "payment_method_types");
        }
        String threeDs = null;
        if (p.get("payment_method_options") != null) {
            Object pmo = p.get("payment_method_options");
            if (!(pmo instanceof Map<?, ?> a) || a.size() != 1 || !(a.get("card") instanceof Map<?, ?> c) || c.size() != 1 || !c.containsKey("request_three_d_secure"))
                throw StripeError.invalid("Only payment_method_options[card][request_three_d_secure] is supported by this lab.", "payment_method_options");
            threeDs = String.valueOf(c.get("request_three_d_secure"));
            if (!Set.of("automatic", "any", "challenge").contains(threeDs))
                throw StripeError.invalid("Invalid payment_method_options[card][request_three_d_secure]: must be one of automatic, any, or challenge", "payment_method_options[card][request_three_d_secure]");
        }
        String locale = str(p, "locale");
        if (locale != null && !locale.matches("auto|[a-z]{2,3}(-[A-Za-z0-9]{2,8})?")) throw StripeError.invalid("Invalid locale: " + StripeError.safe(locale), "locale");
        return new Parsed(currency, total, items, success, cancel, ref, meta, email, expires, locale, threeDs);
    }

    private static StripeError tooLarge() {
        return new StripeError(400, "invalid_request_error", "amount_too_large", "The amount must be no more than " + MAX_AMOUNT + " (in the smallest currency unit).", null);
    }
    static String str(Map<String, Object> m, String k) { Object o = m.get(k); return o instanceof String s ? s : null; }

    /** Entero decimal estricto (sin signos '+', espacios ni exponentes). */
    static long intParam(Object v, String path, long min, long max) {
        if (!(v instanceof String s) || !s.matches("-?\\d{1,18}")) throw StripeError.invalid("parameter_invalid_integer", "Invalid integer: " + StripeError.safe(String.valueOf(v instanceof Map ? "[object]" : v)), path);
        long n = Long.parseLong(s);
        if (n < min || n > max) throw StripeError.invalid("Invalid integer: " + n + " (out of range).", path);
        return n;
    }

    /** Mismo criterio que SessionService.checkUrl: solo hosts registrados del comercio, sin userinfo, http(s), max 2048. */
    static void checkUrl(Merchant m, String u, String param) {
        try {
            URI uri = URI.create(u);
            boolean okScheme = "https".equals(uri.getScheme()) || "http".equals(uri.getScheme());
            boolean okHost = uri.getHost() != null && uri.getUserInfo() == null && List.of(m.returnHosts().split(",")).contains(uri.getHost());
            if (!okScheme || u.length() > 2048) throw new IllegalArgumentException();
            if (!okHost) throw StripeError.invalid("url_invalid", "Invalid URL: the host of " + param + " is not registered for this account.", param);
        } catch (IllegalArgumentException e) { throw StripeError.invalid("url_invalid", "Not a valid URL", param); }
    }
}
