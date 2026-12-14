package com.paylab.core.provider.paypal;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.paylab.core.config.Props;
import com.paylab.core.merchant.Merchant;
import com.paylab.core.merchant.MerchantRepo;
import com.paylab.core.provider.NotificationEvent;
import com.paylab.core.provider.ProviderRefs;
import com.paylab.core.security.RateLimiter;
import com.paylab.core.session.SessionRow;
import com.paylab.core.util.Crypto;
import java.nio.charset.StandardCharsets;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.Base64;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;

class PaypalUnitTests {
    static final ObjectMapper OM = new ObjectMapper();
    static Props props() { return new Props(Base64.getEncoder().encodeToString(new byte[32]), "x", "http://localhost:8080", "http://a", 30, "X-Real-IP", 120, 20, 3, 20, 8, 3, ""); }
    static JsonNode json(String s) { try { return OM.readTree(s); } catch (Exception e) { throw new RuntimeException(e); } }
    static Merchant merchant(String id, String secret) {
        return new Merchant(id, "n", null, Crypto.sha256Hex(secret), "http://x/hook", "", "localhost", "paypal", "lab_pp_client_" + id, null);
    }

    // ---------------- firma y certificado
    @Test void crc32OfficialCheckValue() {
        // Valor de verificacion estandar de CRC-32 (ISO-HDLC): CRC("123456789") = 0xCBF43926.
        assertEquals(0xCBF43926L, PaypalSigner.crc32("123456789".getBytes(StandardCharsets.US_ASCII)));
        assertEquals("tid|2026-12-14T10:00:00Z|WH1|3421780262", PaypalSigner.signedString("tid", "2026-12-14T10:00:00Z", "WH1", "123456789".getBytes()));
    }
    @Test void signerSignsAndVerifiesWithCertificateFromPem() throws Exception {
        PaypalSigner s = new PaypalSigner();
        assertTrue(s.certId().matches("CERT-[0-9a-f]{8}-[0-9a-f]{8}-[0-9a-f]{8}"));
        String pem = s.certPem();
        assertTrue(pem.startsWith("-----BEGIN CERTIFICATE-----\n") && pem.endsWith("-----END CERTIFICATE-----\n"));
        // Un cliente descarga el PEM y obtiene la clave publica de ahi.
        byte[] der = Base64.getMimeDecoder().decode(pem.replace("-----BEGIN CERTIFICATE-----", "").replace("-----END CERTIFICATE-----", ""));
        X509Certificate c = (X509Certificate) CertificateFactory.getInstance("X.509").generateCertificate(new java.io.ByteArrayInputStream(der));
        c.checkValidity();
        c.verify(c.getPublicKey());                       // autofirmado
        assertEquals(c.getSubjectX500Principal(), c.getIssuerX500Principal());
        assertEquals("SHA256withRSA", c.getSigAlgName());
        byte[] body = "{\"id\":\"WH-1\"}".getBytes(StandardCharsets.UTF_8);
        String sig = s.sign("tid-1", "2026-12-14T10:00:00Z", "WEBHOOKID1", body);
        assertTrue(PaypalSigner.verify(c.getPublicKey(), sig, "tid-1", "2026-12-14T10:00:00Z", "WEBHOOKID1", body));
        assertFalse(PaypalSigner.verify(c.getPublicKey(), sig, "tid-2", "2026-12-14T10:00:00Z", "WEBHOOKID1", body));
        assertFalse(PaypalSigner.verify(c.getPublicKey(), sig, "tid-1", "2026-12-14T10:00:01Z", "WEBHOOKID1", body));
        assertFalse(PaypalSigner.verify(c.getPublicKey(), sig, "tid-1", "2026-12-14T10:00:00Z", "OTHERWH", body));
        assertFalse(PaypalSigner.verify(c.getPublicKey(), sig, "tid-1", "2026-12-14T10:00:00Z", "WEBHOOKID1", "{\"id\": \"WH-1\"}".getBytes()));
        assertFalse(PaypalSigner.verify(c.getPublicKey(), "!!notbase64", "tid-1", "t", "w", body));
        assertNotEquals(s.certId(), new PaypalSigner().certId());
    }

    // ---------------- montos
    @Test void moneyValidation() {
        assertEquals(1000, PaypalMoney.minor(json("{\"value\":\"10.00\",\"currency_code\":\"USD\"}"), "/a"));
        assertEquals(1050, PaypalMoney.minor(json("{\"value\":\"10.5\"}"), "/a"));
        assertEquals(1, PaypalMoney.minor(json("{\"value\":\"0.01\"}"), "/a"));
        assertEquals("1234.50", PaypalMoney.fmt(123450));
        PaypalException e = assertThrows(PaypalException.class, () -> PaypalMoney.minor(json("{\"value\":10}"), "/a"));
        assertEquals(400, e.status);                      // numero JSON, no string
        assertEquals(422, assertThrows(PaypalException.class, () -> PaypalMoney.minor(json("{\"value\":\"10.001\"}"), "/a")).status);
        for (String bad : new String[]{"-1.00", "0", "0.00", "abc", "1e3", ".5", "01.00", " 1.00", "1,00", "9999999999"})
            assertThrows(PaypalException.class, () -> PaypalMoney.minor(json("{\"value\":\"" + bad + "\"}"), "/a"), bad);
        assertThrows(PaypalException.class, () -> PaypalMoney.minor(json("{\"value\":\"1000000.00\"}"), "/a"));
        assertThrows(PaypalException.class, () -> PaypalMoney.currency(json("{\"currency_code\":\"EUR\"}"), "/a"));
        assertThrows(PaypalException.class, () -> PaypalMoney.currency(json("{\"currency_code\":\"usd\"}"), "/a"));
        assertEquals("MXN", PaypalMoney.currency(json("{\"currency_code\":\"MXN\"}"), "/a"));
    }
    @Test void breakdownMustAddUp() {
        JsonNode ok = json("{\"currency_code\":\"USD\",\"value\":\"110.00\",\"breakdown\":{\"item_total\":{\"currency_code\":\"USD\",\"value\":\"100.00\"},\"shipping\":{\"currency_code\":\"USD\",\"value\":\"15.00\"},\"discount\":{\"currency_code\":\"USD\",\"value\":\"5.00\"}}}");
        PaypalMoney.checkBreakdown(ok, "USD", 11000, "/a");
        PaypalException e = assertThrows(PaypalException.class, () -> PaypalMoney.checkBreakdown(ok, "USD", 11500, "/a"));
        assertEquals("AMOUNT_MISMATCH", e.details.get(0).get("issue"));
    }

    // ---------------- ids
    @Test void idsAreOpaque17Chars() {
        Set<String> seen = new HashSet<>();
        for (int i = 0; i < 500; i++) { String id = PaypalIds.newId(); assertTrue(id.matches("[0-9A-Z]{17}")); assertTrue(seen.add(id)); }
        assertTrue(PaypalIds.valid("5O190127TN364715T")); assertFalse(PaypalIds.valid("5o190127tn364715t")); assertFalse(PaypalIds.valid("../etc"));
        assertTrue(PaypalIds.payerId("ses_x").matches("[0-9A-Z]{13}"));
        assertEquals(PaypalIds.payerId("ses_x"), PaypalIds.payerId("ses_x"));
        assertTrue(PaypalIds.webhookEventId("evt_a").matches("WH-[0-9A-Z]{17}-[0-9A-Z]{17}"));
        assertEquals(PaypalIds.webhookEventId("evt_a"), PaypalIds.webhookEventId("evt_a"));
        assertNotEquals(PaypalIds.webhookEventId("evt_a"), PaypalIds.webhookEventId("evt_b"));
    }

    // ---------------- politicas
    @Test void webhookRetryScheduleIs25RetriesOver3Days() {
        long[] b = PaypalPolicy.WEBHOOK_BACKOFF;
        assertEquals(25, b.length);
        assertEquals(3 * 86_400L, java.util.Arrays.stream(b).sum());
        for (long x : b) assertTrue(x >= 60);
        assertEquals(60, b[0]);
    }
    @Test void authorizationPhases() {
        assertEquals(PaypalPolicy.AuthPhase.HONORED, PaypalPolicy.phase(0));
        assertEquals(PaypalPolicy.AuthPhase.HONORED, PaypalPolicy.phase(3 * 86_400L - 1));
        assertEquals(PaypalPolicy.AuthPhase.VALID, PaypalPolicy.phase(3 * 86_400L));
        assertEquals(PaypalPolicy.AuthPhase.VALID, PaypalPolicy.phase(29 * 86_400L - 1));
        assertEquals(PaypalPolicy.AuthPhase.EXPIRED_CAPTURE, PaypalPolicy.phase(29 * 86_400L));
        assertEquals(PaypalPolicy.AuthPhase.VOID_DUE, PaypalPolicy.phase(30 * 86_400L));
    }

    // ---------------- OAuth y tokens
    private PaypalAuth auth(MerchantRepo repo) { return new PaypalAuth(repo, new RateLimiter(), props()); }
    private static MockHttpServletRequest basic(String id, String secret) {
        MockHttpServletRequest r = new MockHttpServletRequest(); r.setAttribute("clientIp", "10.0.0.1");
        r.addHeader("Authorization", "Basic " + Base64.getEncoder().encodeToString((id + ":" + secret).getBytes(StandardCharsets.UTF_8)));
        return r;
    }
    @Test void oauthIssuesOpaqueExpiringBearerAndRejectsBadCredentials() {
        MerchantRepo repo = mock(MerchantRepo.class);
        Merchant m = merchant("1", "lab_pp_secret_ok");
        when(repo.findByLookup("paypal", "lab_pp_client_1")).thenReturn(Optional.of(m));
        when(repo.find("1")).thenReturn(Optional.of(m));
        PaypalAuth a = auth(repo);
        Map<String, Object> t = a.issue(basic("lab_pp_client_1", "lab_pp_secret_ok"), "client_credentials");
        assertEquals("Bearer", t.get("token_type")); assertEquals(900L, t.get("expires_in"));
        String tok = (String) t.get("access_token");
        assertTrue(tok.startsWith("A21AA") && tok.length() > 60);
        assertNotEquals(tok, a.issue(basic("lab_pp_client_1", "lab_pp_secret_ok"), "client_credentials").get("access_token"));
        MockHttpServletRequest api = new MockHttpServletRequest(); api.setAttribute("clientIp", "10.0.0.1"); api.addHeader("Authorization", "Bearer " + tok);
        assertEquals("1", a.bearer(api).id());
        // el token en claro no queda guardado: tras expirar (limpieza) deja de valer
        a.sweep(System.currentTimeMillis() + 901_000);
        assertEquals(0, a.activeTokens());
        assertEquals(401, assertThrows(PaypalException.class, () -> a.bearer(api)).status);
        // credenciales malas
        PaypalAuth.OAuthError e = assertThrows(PaypalAuth.OAuthError.class, () -> a.issue(basic("lab_pp_client_1", "lab_pp_secret_bad"), "client_credentials"));
        assertEquals(401, e.status); assertEquals("invalid_client", e.error);
        assertEquals(401, assertThrows(PaypalAuth.OAuthError.class, () -> a.issue(basic("nobody", "x"), "client_credentials")).status);
        assertEquals(400, assertThrows(PaypalAuth.OAuthError.class, () -> a.issue(basic("lab_pp_client_1", "lab_pp_secret_ok"), "password")).status);
        MockHttpServletRequest none = new MockHttpServletRequest(); none.setAttribute("clientIp", "10.0.0.2");
        assertEquals(401, assertThrows(PaypalAuth.OAuthError.class, () -> a.issue(none, "client_credentials")).status);
        MockHttpServletRequest junk = new MockHttpServletRequest(); junk.setAttribute("clientIp", "10.0.0.3"); junk.addHeader("Authorization", "Basic %%%");
        assertEquals(401, assertThrows(PaypalAuth.OAuthError.class, () -> a.issue(junk, "client_credentials")).status);
    }
    @Test void bruteForceIsBlocked() {
        MerchantRepo repo = mock(MerchantRepo.class);
        when(repo.findByLookup(any(), any())).thenReturn(Optional.empty());
        PaypalAuth a = auth(repo);
        int last = 0;
        for (int i = 0; i < 14; i++) last = assertThrows(PaypalAuth.OAuthError.class, () -> a.issue(basic("x", "y"), "client_credentials")).status;
        assertEquals(429, last);
    }
    @Test void bearerOfAnotherProfileIsRejected() {
        MerchantRepo repo = mock(MerchantRepo.class);
        Merchant m = new Merchant("g", "n", "k", "h", "u", "", "localhost", "generic", null, null);
        Merchant pp = merchant("1", "s");
        when(repo.findByLookup("paypal", "lab_pp_client_1")).thenReturn(Optional.of(pp));
        when(repo.find("1")).thenReturn(Optional.of(m)); // simula un comercio que cambio de perfil
        PaypalAuth a = auth(repo);
        String tok = (String) a.issue(basic("lab_pp_client_1", "s"), "client_credentials").get("access_token");
        MockHttpServletRequest api = new MockHttpServletRequest(); api.setAttribute("clientIp", "10.0.0.1"); api.addHeader("Authorization", "Bearer " + tok);
        assertEquals(401, assertThrows(PaypalException.class, () -> a.bearer(api)).status);
    }

    // ---------------- validacion de ordenes
    private PaypalOrders orders() {
        return new PaypalOrders(mock(com.paylab.core.session.SessionService.class), mock(ProviderRefs.class), mock(com.paylab.core.webhook.WebhookService.class),
                mock(org.springframework.jdbc.core.simple.JdbcClient.class), new PaypalResources(props()), OM, props());
    }
    private static String order(String intent, String extra) {
        return "{\"intent\":\"" + intent + "\",\"purchase_units\":[{\"reference_id\":\"pedido-1\",\"amount\":{\"currency_code\":\"USD\",\"value\":\"10.00\"}}]," + extra + "}";
    }
    @Test void orderValidation() {
        PaypalOrders o = orders();
        String ctx = "\"payment_source\":{\"paypal\":{\"experience_context\":{\"return_url\":\"https://t.local/r\",\"cancel_url\":\"https://t.local/c\",\"user_action\":\"PAY_NOW\"}}}";
        PaypalOrders.Parsed p = o.validate(json(order("CAPTURE", ctx)));
        assertEquals(1000, p.minor()); assertTrue(p.source()); assertEquals("pedido-1", p.refId()); assertEquals("https://t.local/r", p.returnUrl());
        // application_context heredado, sin payment_source
        PaypalOrders.Parsed q = o.validate(json(order("AUTHORIZE", "\"application_context\":{\"return_url\":\"https://t.local/r\"}")));
        assertFalse(q.source()); assertNull(q.cancelUrl());
        assertEquals(400, assertThrows(PaypalException.class, () -> o.validate(json(order("SALE", ctx)))).status);
        assertEquals(400, assertThrows(PaypalException.class, () -> o.validate(json("{\"intent\":\"CAPTURE\"}"))).status);
        assertEquals(400, assertThrows(PaypalException.class, () -> o.validate(json("{\"intent\":\"CAPTURE\",\"purchase_units\":[]}"))).status);
        assertEquals(400, assertThrows(PaypalException.class, () -> o.validate(json(order("CAPTURE", "\"x\":1")))).status);  // sin return_url
        String two = "{\"intent\":\"CAPTURE\",\"purchase_units\":[{\"amount\":{\"currency_code\":\"USD\",\"value\":\"1.00\"}},{\"amount\":{\"currency_code\":\"USD\",\"value\":\"1.00\"}}]," + ctx + "}";
        assertEquals(422, assertThrows(PaypalException.class, () -> o.validate(json(two))).status);
        // tarjeta por esta API: prohibido
        PaypalException card = assertThrows(PaypalException.class, () -> o.validate(json(order("CAPTURE", "\"payment_source\":{\"card\":{\"number\":\"4111111111111111\"}}"))));
        assertEquals(422, card.status);
        assertThrows(PaypalException.class, () -> o.validate(json(order("CAPTURE", "\"payment_source\":{\"paypal\":{\"experience_context\":{\"return_url\":\"https://t.local/r\",\"user_action\":\"NOPE\"}}}"))));
        assertThrows(PaypalException.class, () -> o.validate(json(order("CAPTURE", "\"payment_source\":{\"paypal\":{\"experience_context\":{\"return_url\":5}}}"))));
    }
    @Test void orderStatusMapping() {
        PaypalOrders o = orders();
        Map<String, String> open = new LinkedHashMap<>(Map.of("stage", "OPEN", "source", "0"));
        Map<String, String> openPs = new LinkedHashMap<>(Map.of("stage", "OPEN", "source", "1"));
        assertEquals("CREATED", o.statusOf(open, row("CREATED"), null, false));
        assertEquals("CREATED", o.statusOf(open, row("PENDING_AUTH"), null, false));
        assertEquals("PAYER_ACTION_REQUIRED", o.statusOf(openPs, row("CREATED"), null, false));
        assertEquals("PAYER_ACTION_REQUIRED", o.statusOf(open, row("THREEDS_REQUIRED"), null, false));
        assertEquals("APPROVED", o.statusOf(open, row("APPROVED"), null, false));
        for (String s : new String[]{"CANCELLED", "EXPIRED", "DECLINED", "ERROR"}) assertEquals("VOIDED", o.statusOf(open, row(s), null, false));
        Map<String, String> done = Map.of("stage", "COMPLETED", "source", "0");
        assertEquals("COMPLETED", o.statusOf(done, row("APPROVED"), null, true));
        assertEquals("VOIDED", o.statusOf(done, row("APPROVED"), Map.of("status", "VOIDED"), false));
        assertEquals("COMPLETED", o.statusOf(done, row("APPROVED"), Map.of("status", "VOIDED"), true));
        assertEquals("SAVED", o.statusOf(Map.of("stage", "SAVED", "source", "0"), row("APPROVED"), null, true));
    }
    @Test void mockResponseHeader() {
        PaypalOrders o = orders();
        assertEquals("INSTRUMENT_DECLINED", o.mockCode("{\"mock_application_codes\":\"INSTRUMENT_DECLINED\"}"));
        assertNull(o.mockCode(null));
        assertEquals(400, assertThrows(PaypalException.class, () -> o.mockCode("INSTRUMENT_DECLINED")).status);
        assertEquals(400, assertThrows(PaypalException.class, () -> o.mockCode("{\"mock_application_codes\":\"lower; drop\"}")).status);
    }
    @Test void requestIdValidationAndCanonicalBodyHash() {
        PaypalOrders o = orders();
        PaypalOrders.checkRequestId("7b92603e-77ed-4896-8e78-5dea2050476a");
        PaypalOrders.checkRequestId(null);
        assertThrows(PaypalException.class, () -> PaypalOrders.checkRequestId(""));
        assertThrows(PaypalException.class, () -> PaypalOrders.checkRequestId("a".repeat(10001)));
        assertThrows(PaypalException.class, () -> PaypalOrders.checkRequestId("bad\r\nheader"));
        assertEquals(o.canonicalHash(json("{\"a\":1,\"b\":{\"c\":[1,2]}}")), o.canonicalHash(json("{ \"b\":{\"c\":[1,2]}, \"a\":1 }")));
        assertNotEquals(o.canonicalHash(json("{\"a\":1}")), o.canonicalHash(json("{\"a\":2}")));
        assertNotEquals(o.canonicalHash(json("{\"a\":\"1\"}")), o.canonicalHash(json("{\"a\":1}")));
    }
    @Test void invalidJsonBodyIsRejected() {
        PaypalOrders o = orders();
        for (String bad : new String[]{"{", "[]", "\"x\"", "{} trailing", "null"}) assertThrows(PaypalException.class, () -> o.parse(bad, true), bad);
        assertTrue(o.parse("", false).isEmpty());
    }

    private static SessionRow row(String status) {
        return new SessionRow("ses_x", "1", "ref", 1000, "USD", status, "https://t.local/r", "https://t.local/c", OffsetDateTime.now().plusMinutes(30), OffsetDateTime.now());
    }

    // ---------------- adaptador: notificacion firmada y retorno
    private static ProviderRefs.Ref orderRef(String id) {
        return new ProviderRefs.Ref("paypal", "order", id, "ses_x", "1", new LinkedHashMap<>(Map.of("intent", "CAPTURE", "currency", "USD", "amount", "1000", "ref_id", "ped-1", "source", "1", "stage", "OPEN")));
    }
    @Test void adapterBuildsSignedEventAndRedirects() throws Exception {
        ProviderRefs refs = mock(ProviderRefs.class);
        when(refs.forSession("paypal", "order", "ses_x")).thenReturn(Optional.of(orderRef("5O190127TN364715T")));
        PaypalSigner signer = new PaypalSigner();
        PaypalAdapter ad = new PaypalAdapter(OM, refs, signer, new PaypalResources(props()), props());
        Merchant m = merchant("1", "s");
        Map<String, Object> snap = new LinkedHashMap<>(Map.of("id", "ses_x", "status", "APPROVED", "reference", "ped-1", "amount", 1000, "currency", "USD"));
        long created = Instant.parse("2026-12-14T10:00:00Z").getEpochSecond();
        var n = ad.buildNotification(m, Map.of("webhook_id", "LABWH1234567"), new NotificationEvent("evt_1", "payment.approved", created, snap), 1);
        assertNotNull(n);
        JsonNode ev = json(n.body());
        assertEquals("CHECKOUT.ORDER.APPROVED", ev.get("event_type").asText());
        assertTrue(ev.get("id").asText().matches("WH-[0-9A-Z]{17}-[0-9A-Z]{17}"));
        assertEquals("5O190127TN364715T", ev.get("resource").get("id").asText());
        assertEquals("APPROVED", ev.get("resource").get("status").asText());
        assertEquals("1000".length(), 4);
        assertEquals("10.00", ev.get("resource").get("purchase_units").get(0).get("amount").get("value").asText());
        assertTrue(n.url().equals("http://x/hook"));
        var h = n.headers();
        assertTrue(h.get("PAYPAL-CERT-URL").endsWith("/paypal/certs/" + signer.certId() + ".pem"));
        assertEquals("SHA256withRSA", h.get("PAYPAL-AUTH-ALGO"));
        assertTrue(PaypalSigner.verify(signer.publicKey(), h.get("PAYPAL-TRANSMISSION-SIG"), h.get("PAYPAL-TRANSMISSION-ID"),
                h.get("PAYPAL-TRANSMISSION-TIME"), "LABWH1234567", n.body().getBytes(StandardCharsets.UTF_8)));
        // reintento: cuerpo identico, transmission id distinto
        var n2 = ad.buildNotification(m, Map.of("webhook_id", "LABWH1234567"), new NotificationEvent("evt_1", "payment.approved", created, snap), 2);
        assertEquals(n.body(), n2.body()); assertNotEquals(h.get("PAYPAL-TRANSMISSION-ID"), n2.headers().get("PAYPAL-TRANSMISSION-ID"));
        // eventos propios del perfil
        Map<String, Object> s2 = new LinkedHashMap<>(snap); s2.put("resource_type", "capture"); s2.put("summary", "Payment completed for $ 10.00 USD"); s2.put("resource", Map.of("id", "CAP", "status", "COMPLETED"));
        var n3 = ad.buildNotification(m, Map.of("webhook_id", "LABWH1234567"), new NotificationEvent("evt_2", "paypal.PAYMENT.CAPTURE.COMPLETED", created, s2), 1);
        assertEquals("PAYMENT.CAPTURE.COMPLETED", json(n3.body()).get("event_type").asText());
        // sin evento PayPal para abandono; sin webhook_id no se envia
        assertNull(ad.buildNotification(m, Map.of("webhook_id", "X"), new NotificationEvent("evt_3", "payment.declined", created, snap), 1));
        assertNull(ad.buildNotification(m, Map.of(), new NotificationEvent("evt_4", "payment.approved", created, snap), 1));
        // criterio de entregado y calendario
        assertTrue(ad.delivered(200) && ad.delivered(204)); assertFalse(ad.delivered(409)); assertFalse(ad.delivered(301)); assertFalse(ad.delivered(500));
        assertEquals(25, ad.retryBackoffSeconds().length);
        // retorno del comprador
        var ok = ad.redirectAfter(m, row("APPROVED"), Map.of());
        assertEquals("https://t.local/r?token=5O190127TN364715T&PayerID=" + PaypalIds.payerId("ses_x"), ok.toUrl());
        assertEquals("https://t.local/c?token=5O190127TN364715T", ad.redirectAfter(m, row("CANCELLED"), Map.of()).toUrl());
    }

    // ---------------- postback de verificacion
    @Test void verifyWebhookSignaturePostback() throws Exception {
        PaypalSigner signer = new PaypalSigner();
        MerchantRepo repo = mock(MerchantRepo.class);
        Merchant m = merchant("1", "s");
        when(repo.config(m)).thenReturn(Map.of("webhook_id", "LABWH1234567"));
        PaypalAuth auth = mock(PaypalAuth.class);
        when(auth.bearer(any())).thenReturn(m);
        PaypalWebhookController c = new PaypalWebhookController(auth, signer, repo, OM, props());
        String event = "{\"id\":\"WH-1\",\"event_type\":\"PAYMENT.CAPTURE.COMPLETED\",\"summary\":\"caf\\u00E9 {\\\"x\\\"}\",\"resource\":{\"id\":\"C1\",\"nested\":{\"a\":[1,2,{}]}}}";
        String time = Instant.now().toString().replaceAll("\\.\\d+", ""), tid = java.util.UUID.randomUUID().toString();
        String sig = signer.sign(tid, time, "LABWH1234567", event.getBytes(StandardCharsets.UTF_8));
        String certUrl = "http://localhost:8080/paypal/certs/" + signer.certId() + ".pem";
        assertEquals("SUCCESS", post(c, certUrl, tid, sig, time, "LABWH1234567", event));
        // espacios distintos en el evento (re-serializado por el cliente): se tolera la forma compacta equivalente
        assertEquals("SUCCESS", post(c, certUrl, tid, sig, time, "LABWH1234567", OM.readTree(event).toPrettyString()));
        // alterado
        assertEquals("FAILURE", post(c, certUrl, tid, sig, time, "LABWH1234567", event.replace("C1", "C2")));
        assertEquals("FAILURE", post(c, certUrl, tid, "AAAA" + sig.substring(4), time, "LABWH1234567", event));
        assertEquals("FAILURE", post(c, certUrl, tid + "x", sig, time, "LABWH1234567", event));
        // webhook_id equivocado, cert ajeno, host ajeno, algoritmo distinto
        assertEquals("FAILURE", post(c, certUrl, tid, sig, time, "OTHERWEBHOOK", event));
        assertEquals("FAILURE", post(c, "http://localhost:8080/paypal/certs/CERT-00000000-00000000-00000000.pem", tid, sig, time, "LABWH1234567", event));
        assertEquals("FAILURE", post(c, "https://evil.example/paypal/certs/" + signer.certId() + ".pem", tid, sig, time, "LABWH1234567", event));
        assertEquals("FAILURE", post(c, "http://localhost:8080/other/" + signer.certId() + ".pem", tid, sig, time, "LABWH1234567", event));
        // fuera de ventana (replay antiguo)
        String old = Instant.now().minusSeconds(3600).toString().replaceAll("\\.\\d+", "");
        String oldSig = signer.sign(tid, old, "LABWH1234567", event.getBytes(StandardCharsets.UTF_8));
        assertEquals("FAILURE", post(c, certUrl, tid, oldSig, old, "LABWH1234567", event));
        // esquema
        assertEquals(400, assertThrows(PaypalException.class, () -> c.verify(new MockHttpServletRequest(), "{\"auth_algo\":\"SHA256withRSA\"}".getBytes())).status);
        assertEquals(400, assertThrows(PaypalException.class, () -> c.verify(new MockHttpServletRequest(), "no json".getBytes())).status);
        assertEquals("CERT-1", c.certIdOf("http://localhost:8080/paypal/certs/CERT-1.pem"));
        assertNull(c.certIdOf("http://user@localhost:8080/paypal/certs/CERT-1.pem"));
        assertNull(c.certIdOf("file:///paypal/certs/CERT-1.pem"));
    }
    private static String post(PaypalWebhookController c, String certUrl, String tid, String sig, String time, String wid, String event) throws Exception {
        String body = "{\"auth_algo\":\"SHA256withRSA\",\"cert_url\":\"" + certUrl + "\",\"transmission_id\":\"" + tid + "\",\"transmission_sig\":\"" + sig
                + "\",\"transmission_time\":\"" + time + "\",\"webhook_id\":\"" + wid + "\",\"webhook_event\":" + event + "}";
        return (String) c.verify(new MockHttpServletRequest(), body.getBytes(StandardCharsets.UTF_8)).getBody().get("verification_status");
    }
}
