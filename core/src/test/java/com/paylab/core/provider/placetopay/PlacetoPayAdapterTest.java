package com.paylab.core.provider.placetopay;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.paylab.core.merchant.Merchant;
import com.paylab.core.provider.Notification;
import com.paylab.core.provider.NotificationEvent;
import com.paylab.core.provider.ProviderRefs;
import com.paylab.core.session.SessionRow;
import java.security.MessageDigest;
import java.time.OffsetDateTime;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

class PlacetoPayAdapterTest {
    static final String SECRET = "lab_ptp_secret_0123456789abcdef";
    final Merchant m = new Merchant("mer_ptp_x", "n", null, null, "http://ptp-receiver:9300/notify/1", "", "localhost", "placetopay", "lab_l", "");
    final ObjectMapper om = new ObjectMapper();

    private PlacetoPayAdapter adapter(Map<String, String> data) {
        ProviderRefs refs = mock(ProviderRefs.class);
        when(refs.forSession("placetopay", "request", "ses_1")).thenReturn(Optional.of(new ProviderRefs.Ref("placetopay", "request", "4821937465012", "ses_1", "mer_ptp_x", data)));
        return new PlacetoPayAdapter(om, refs);
    }
    private NotificationEvent ev(String status) {
        return new NotificationEvent("evt_1", "payment.x", 1_700_000_000L, Map.of("id", "ses_1", "status", status, "reference", "ORD-1", "amount", 1000L, "currency", "COP"));
    }

    @Test void approvedNotificationIsSignedPerOfficialFormula() throws Exception {
        Notification n = adapter(new HashMap<>()).buildNotification(m, Map.of("secret_key", SECRET), ev("APPROVED"), 1);
        assertEquals("http://ptp-receiver:9300/notify/1", n.url()); // solo la URL registrada
        JsonNode j = om.readTree(n.body());
        assertEquals("APPROVED", j.at("/status/status").asText()); assertEquals("00", j.at("/status/reason").asText());
        assertTrue(j.get("requestId").isIntegralNumber()); assertEquals(4821937465012L, j.get("requestId").asLong());
        assertEquals("ORD-1", j.get("reference").asText());
        String date = j.at("/status/date").asText();
        assertEquals("2023-11-14T17:13:20-05:00", date);
        // Recalculo independiente: SHA-256(requestId + status + date + secretKey), hex minuscula, prefijo sha256:
        String expected = "sha256:" + java.util.HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                .digest(("4821937465012" + "APPROVED" + date + SECRET).getBytes()));
        assertEquals(expected, j.get("signature").asText());
        assertFalse(n.body().contains(SECRET));
    }
    @Test void cancelByMerchantIsMC_andUserCancelIsQuestionC() throws Exception {
        var mer = om.readTree(adapter(Map.of("cancelledBy", "merchant")).buildNotification(m, Map.of("secret_key", SECRET), ev("CANCELLED"), 1).body());
        assertEquals("MC", mer.at("/status/reason").asText());
        var usr = om.readTree(adapter(new HashMap<>()).buildNotification(m, Map.of("secret_key", SECRET), ev("CANCELLED"), 1).body());
        assertEquals("?C", usr.at("/status/reason").asText()); assertEquals("REJECTED", usr.at("/status/status").asText());
    }
    @Test void noRetriesAndDeliveredOnly2xx() {
        var a = adapter(new HashMap<>());
        assertEquals(0, a.retryBackoffSeconds().length);
        assertTrue(a.delivered(200)); assertTrue(a.delivered(204)); assertFalse(a.delivered(500)); assertFalse(a.delivered(409));
    }
    @Test void sessionsNotCreatedByThisApiAreNotNotified() {
        ProviderRefs refs = mock(ProviderRefs.class); when(refs.forSession(any(), any(), any())).thenReturn(Optional.empty());
        assertNull(new PlacetoPayAdapter(om, refs).buildNotification(m, Map.of("secret_key", SECRET), ev("APPROVED"), 1));
    }
    @Test void pendingIsNotNotified() { assertNull(adapter(new HashMap<>()).buildNotification(m, Map.of("secret_key", SECRET), ev("CREATED"), 1)); }
    @Test void returnRedirectCarriesNoStatusParams() {
        var a = adapter(new HashMap<>());
        var s = new SessionRow("ses_1", "mer_ptp_x", "R", 100, "COP", "APPROVED", "http://localhost/r", "http://localhost/c", OffsetDateTime.now(), OffsetDateTime.now());
        assertEquals("http://localhost/r", a.redirectAfter(m, s, Map.of()).toUrl());
        var c = new SessionRow("ses_1", "mer_ptp_x", "R", 100, "COP", "CANCELLED", "http://localhost/r", "http://localhost/c", OffsetDateTime.now(), OffsetDateTime.now());
        assertEquals("http://localhost/c", a.redirectAfter(m, c, Map.of()).toUrl());
    }
}
