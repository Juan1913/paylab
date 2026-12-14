package com.paylab.core.provider.placetopay;

import static org.junit.jupiter.api.Assertions.*;

import java.time.Instant;
import org.junit.jupiter.api.Test;

class PtpStatusTest {
    static final String D = "2021-11-30T15:49:47-05:00";
    @Test void sessionMapping() {
        assertEquals("PENDING", PtpStatus.forSession("CREATED", false, D).status());
        assertEquals("PT", PtpStatus.forSession("THREEDS_REQUIRED", false, D).reason());
        assertEquals("APPROVED", PtpStatus.forSession("APPROVED", false, D).status());
        assertEquals("00", PtpStatus.forSession("APPROVED", false, D).reason());
        assertEquals("REJECTED", PtpStatus.forSession("DECLINED", false, D).status());
        assertEquals("XN", PtpStatus.forSession("DECLINED", false, D).reason());
        assertEquals("MC", PtpStatus.forSession("CANCELLED", true, D).reason());
        assertEquals("?C", PtpStatus.forSession("CANCELLED", false, D).reason());
        assertEquals("REJECTED", PtpStatus.forSession("EXPIRED", false, D).status());
        assertFalse(PtpStatus.forSession("PENDING_AUTH", false, D).isFinal());
        assertTrue(PtpStatus.forSession("EXPIRED", false, D).isFinal());
    }
    @Test void otherDocumentedStatuses() {
        assertEquals("APPROVED_PARTIAL", PtpStatus.approvedPartial(D).status()); assertEquals("P0", PtpStatus.approvedPartial(D).reason());
        assertEquals("PARTIAL_EXPIRED", PtpStatus.partialExpired(D).status()); assertEquals("PX", PtpStatus.partialExpired(D).reason());
        assertEquals("PENDING_CONFIRMATION", PtpStatus.pendingConfirmation(D).status());
        assertEquals("FAILED", PtpStatus.failed("401", "x").status());
        assertEquals("OK", PtpStatus.ok("PC", "x").status());
    }
    @Test void dateFormatIsPhpC() {
        assertEquals("2021-11-30T15:08:27-05:00", PtpStatus.fmt(Instant.parse("2021-11-30T20:08:27Z")));
        assertTrue(PtpStatus.now().matches("\\d{4}-\\d\\d-\\d\\dT\\d\\d:\\d\\d:\\d\\d-05:00"));
    }
    @Test void amountFormatting() {
        assertEquals(100L, PtpService.amount("USD", 10000).get("total"));
        assertEquals("100.50", PtpService.amount("USD", 10050).get("total").toString());
    }
}
