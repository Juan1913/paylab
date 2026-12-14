package com.paylab.core.provider.transbank;

import static org.junit.jupiter.api.Assertions.*;

import java.time.Instant;
import org.junit.jupiter.api.Test;

/** Vectores tomados de los ejemplos de la referencia oficial (https://www.transbankdevelopers.cl/referencia/webpay). */
class TbkRulesTest {
    private static final long H = 3_600_000L, D = 86_400_000L;

    @Test void officialCreateExampleFields() {
        assertTrue(TbkRules.validBuyOrder("ordenCompra12345678"));
        assertTrue(TbkRules.validSessionId("sesion1234557545"));
    }
    @Test void buyOrderLimitsAndCharset() {
        assertTrue(TbkRules.validBuyOrder("A".repeat(26)));
        assertFalse(TbkRules.validBuyOrder("A".repeat(27)));
        assertFalse(TbkRules.validBuyOrder(""));
        assertFalse(TbkRules.validBuyOrder("ordenComprá"));      // sin acentos
        assertFalse(TbkRules.validBuyOrder("orden compra"));          // espacio no permitido
        assertTrue(TbkRules.validBuyOrder("|_=&%.,~:/?[+!@()>-"));    // simbolos documentados
        assertFalse(TbkRules.validBuyOrder("a;b"));
        assertFalse(TbkRules.validBuyOrder("a\nb"));
        assertFalse(TbkRules.validBuyOrder(null));
    }
    @Test void sessionIdLimits() {
        assertTrue(TbkRules.validSessionId("x".repeat(61)));
        assertFalse(TbkRules.validSessionId("x".repeat(62)));
        assertFalse(TbkRules.validSessionId("a\r\nb"));
    }
    @Test void tokenIs64OpaqueChars() {
        assertTrue(TbkRules.validToken("a".repeat(64)));
        assertFalse(TbkRules.validToken("a".repeat(63)));
        assertFalse(TbkRules.validToken("A".repeat(64)));
        assertFalse(TbkRules.validToken("../".repeat(21) + "a"));
    }
    @Test void dateFormatsMatchOfficialExamples() {
        // ejemplo oficial: transaction_date 2019-05-22T16:41:21.063Z, accounting_date 0522
        long ms = Instant.parse("2019-05-22T16:41:21.063Z").toEpochMilli();
        assertEquals("2019-05-22T16:41:21.063Z", TbkRules.transactionDate(ms));
        assertEquals("0522", TbkRules.accountingDate(ms));
        // ejemplo oficial refund: authorization_date 2019-03-20T20:18:20Z (sin milisegundos)
        assertEquals("2019-03-20T20:18:20Z", TbkRules.authorizationDate(Instant.parse("2019-03-20T20:18:20Z").toEpochMilli()));
    }
    @Test void commerceCodeFormat() {
        assertTrue(TbkRules.validCommerceCode("597900000001"));
        assertFalse(TbkRules.validCommerceCode("59790000000"));
        assertFalse(TbkRules.validCommerceCode("59790000000a"));
    }
    @Test void publishedIntegrationCredentialsAreRefused() {
        assertTrue(TbkRules.isPublishedIntegrationCredential("597055555532", "lab_tbk_x"));
        assertTrue(TbkRules.isPublishedIntegrationCredential("597900000001", "579b532a7440bb0c9079ded94d31ea1615baceb56610332264630d42d0a36b1c"));
        assertFalse(TbkRules.isPublishedIntegrationCredential("597900000001", "lab_tbk_" + "a".repeat(32)));
    }
    @Test void rejectionCodesAreLevel1() {
        assertEquals(-4, TbkRules.rejectionCode("05", null, "DECLINED"));
        assertEquals(-4, TbkRules.rejectionCode("51", null, "DECLINED"));
        assertEquals(-5, TbkRules.rejectionCode("FR", null, "DECLINED"));
        assertEquals(-2, TbkRules.rejectionCode("14", null, "DECLINED"));
        assertEquals(-3, TbkRules.rejectionCode("05", null, "ERROR"));
        assertEquals(-1, TbkRules.rejectionCode(null, null, "DECLINED"));
        for (String c : new String[]{"05", "51", "54", "14", "FR", "91", "3F", "zz"}) assertTrue(TbkRules.rejectionCode(c, null, "DECLINED") < 0);
    }
    @Test void paymentTypesOfPublishedCards() {
        assertEquals("VN", TbkRules.paymentType("405188", "6623"));   // VISA credito
        assertEquals("VD", TbkRules.paymentType("405188", "7763"));   // Redcompra
        assertEquals("VP", TbkRules.paymentType("405188", "6590"));   // prepago VISA
        assertEquals("VP", TbkRules.paymentType("518617", "9480"));   // prepago MC
        assertEquals("VN", TbkRules.paymentType("424242", "4242"));
    }

    // ---- reversa / anulacion
    @Test void fullRefundWithin3HoursIsReversal() {
        var d = TbkRules.decideRefund("AUTHORIZED", 10000, 10000, "VN", 0, 2 * H, 10000, 3 * H, false);
        assertTrue(d.ok()); assertEquals("REVERSED", d.type());
    }
    @Test void refundAfter3HoursIsNullification() {
        var d = TbkRules.decideRefund("AUTHORIZED", 10000, 10000, "VN", 0, 3 * H + 1, 10000, 3 * H, false);
        assertEquals("NULLIFIED", d.type());
    }
    @Test void partialRefundIsNullificationEvenWithin3Hours() {
        assertEquals("NULLIFIED", TbkRules.decideRefund("AUTHORIZED", 10000, 10000, "VN", 0, H, 1000, 3 * H, false).type());
    }
    @Test void nullificationLimit90Days() {
        assertEquals("NULLIFIED", TbkRules.decideRefund("AUTHORIZED", 10000, 10000, "VN", 0, 90 * D, 10000, 3 * H, false).type());
        var d = TbkRules.decideRefund("AUTHORIZED", 10000, 10000, "VN", 0, 90 * D + 1, 10000, 3 * H, false);
        assertFalse(d.ok()); assertEquals("Nullification period exceeded", d.error());
    }
    @Test void amountOverBalanceRejectedWithOfficialText() {
        assertEquals("Amount to refund is bigger than authorized", TbkRules.decideRefund("AUTHORIZED", 10000, 10000, "VN", 0, H, 10001, 3 * H, false).error());
        assertEquals("Amount to refund is bigger than authorized", TbkRules.decideRefund("PARTIALLY_NULLIFIED", 10000, 4000, "VN", 0, 5 * H, 4001, 3 * H, false).error());
        assertEquals("NULLIFIED", TbkRules.decideRefund("PARTIALLY_NULLIFIED", 10000, 4000, "VN", 0, 5 * H, 4000, 3 * H, false).type());
    }
    @Test void debitAndPrepaidOnlyAllowReversals() {
        assertEquals("REVERSED", TbkRules.decideRefund("AUTHORIZED", 5000, 5000, "VD", 0, H, 5000, 3 * H, false).type());
        for (String t : new String[]{"VD", "VP"}) {
            var d = TbkRules.decideRefund("AUTHORIZED", 5000, 5000, t, 0, 4 * H, 5000, 3 * H, false);
            assertEquals("Debit or prepaid transactions only allow reverses, not nullifications.", d.error());
            assertFalse(TbkRules.decideRefund("AUTHORIZED", 5000, 5000, t, 0, H, 100, 3 * H, false).ok());
        }
    }
    @Test void installmentsOnlyAllowTotalNullification() {
        assertFalse(TbkRules.decideRefund("AUTHORIZED", 5000, 5000, "VC", 0, 4 * H, 100, 3 * H, false).ok());
        assertEquals("NULLIFIED", TbkRules.decideRefund("AUTHORIZED", 5000, 5000, "VC", 0, 4 * H, 5000, 3 * H, false).type());
    }
    @Test void refundStatesAndInvalidAmounts() {
        for (String st : new String[]{"INITIALIZED", "FAILED"}) assertEquals("Transaction is not authorized", TbkRules.decideRefund(st, 1, 1, "VN", 0, 0, 1, H, false).error());
        for (String st : new String[]{"NULLIFIED", "REVERSED"}) assertEquals("Transaction already nullified", TbkRules.decideRefund(st, 1, 0, "VN", 0, 0, 1, H, false).error());
        assertFalse(TbkRules.decideRefund("AUTHORIZED", 100, 100, "VN", 0, 0, 0, H, false).ok());
        assertFalse(TbkRules.decideRefund("AUTHORIZED", 100, 100, "VN", 0, 0, -5, H, false).ok());
    }
    @Test void deferredPendingOnlyFullReversal() {
        assertEquals("REVERSED", TbkRules.decideRefund("AUTHORIZED", 5000, 5000, "VN", 0, 5 * D, 5000, 3 * H, true).type());
        assertFalse(TbkRules.decideRefund("AUTHORIZED", 5000, 5000, "VN", 0, H, 100, 3 * H, true).ok());
    }
}
