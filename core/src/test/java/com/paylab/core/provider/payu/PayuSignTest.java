package com.paylab.core.provider.payu;

import static org.junit.jupiter.api.Assertions.*;

import com.paylab.core.provider.payu.PayuSign.Algo;
import java.math.BigDecimal;
import java.util.List;
import org.junit.jupiter.api.Test;

/** Vectores OFICIALES de PayU (docs en developers.payulatam.com/latam/en/docs, leidas 2026-12-14); ver docs/providers/payu.md. */
class PayuSignTest {
    static final String K = "4Vj8eK4rloUd272L48hsrarnUA";
    static BigDecimal bd(String s) { return new BigDecimal(s); }
    static String d(Algo a, String m, String key) { return PayuSign.digest(a, m, key); }

    @Test void formMd5Shas() {
        assertEquals("ba9ffa71559580175585e45ce70b6c37", d(Algo.MD5, K + "~508029~TestPayU~3~USD", K));
        String m = PayuSign.formMessages(K, "508029", "TestPayU", "20000", "COP", null, null, null).get(0);
        assertEquals(K + "~508029~TestPayU~20000~COP", m);
        assertEquals("7ee7cf808ce6a39b17481c54f2c57acc", d(Algo.MD5, m, K));
        assertEquals("fa890d3f94e12b5cdb62e8771453b99b78e7ccdc", d(Algo.SHA, m, K));
        assertEquals("af3899a22336b79db46006491d15813158826f944599bf3bf601e2327f898022", d(Algo.SHA256, m, K));
        assertEquals("eaf61598d5593b366086c9a00aa5746ccad1a6e9b209a1a242fce224202b2b36", d(Algo.HMAC_SHA256, m, K));
        assertEquals("9b269405c01c725fcc5d1667a2e1166a810fd34b5a5ac82295d0f59fddf1c472", d(Algo.HMAC_SHA256, m, "secret123"));
    }
    @Test void formExtraFieldsOrder() {
        var l = PayuSign.formMessages(K, "1", "R", "5", "COP", "VISA", null, "1040");
        assertTrue(l.contains(K + "~1~R~5~COP~VISA~~1040")); assertTrue(l.contains(K + "~1~R~5~COP~VISA~1040"));
        assertEquals(1, PayuSign.formMessages(K, "1", "R", "5", "COP", null, null, null).size());
    }
    @Test void responseRoundingHalfEven() {
        assertEquals("150.2", PayuSign.responseValue(bd("150.25"))); // primer decimal par + 5 -> abajo
        assertEquals("150.4", PayuSign.responseValue(bd("150.35"))); // impar + 5 -> arriba
        assertEquals("150.3", PayuSign.responseValue(bd("150.34")));
        assertEquals("150.0", PayuSign.responseValue(bd("150.00")));
        assertEquals("100.0", PayuSign.responseValue(bd("100")));
        assertEquals("0.2", PayuSign.responseValue(bd("0.15"))); assertEquals("0.4", PayuSign.responseValue(bd("0.45")));
    }
    @Test void responseVectorsMd5() { // estado 6, USD, ref TestPayU04 (doc heredada, ApiKey de sandbox)
        assertEquals("00286dc735bd9eaa8ae3a3a4cbb40688", d(Algo.MD5, PayuSign.responseMessage(K, "508029", "TestPayU04", bd("150.25"), "USD", 6), K));
        assertEquals("9df2bb60e2838170009040982967923f", d(Algo.MD5, PayuSign.responseMessage(K, "508029", "TestPayU04", bd("150.35"), "USD", 6), K));
        assertEquals("779f163be9347a691bcdb25064644795", d(Algo.MD5, PayuSign.responseMessage(K, "508029", "TestPayU04", bd("150.34"), "USD", 6), K));
    }
    @Test void responseVectorsHmac() { // docs actuales (2026-02-01): HMAC-SHA256 con clave secreta test123
        assertEquals("5ac639cc57ea3ceccef66243f7a20412ea4ae0c86b5121ca6aa67597266057d1", d(Algo.HMAC_SHA256, PayuSign.responseMessage(K, "508029", "PayUTest01", bd("150.25"), "USD", 6), "test123"));
        assertEquals("7bbb5dd21b3c668bbfec8455c4f4fd3887dff1caa9c5da3895ddd914065b4905", d(Algo.HMAC_SHA256, PayuSign.responseMessage(K, "508029", "PayUTest01", bd("150.35"), "USD", 6), "test123"));
        assertEquals("50c8aae35caf923fbdbd791d7842b916ab7d6597b7c4032dd92ab67b7bb43e8a", d(Algo.HMAC_SHA256, PayuSign.responseMessage(K, "508029", "PayUTest01", bd("150.34"), "USD", 6), "test123"));
    }
    @Test void confirmationRoundingDiffersFromResponse() {
        assertEquals("150.0", PayuSign.confirmationValue(bd("150.00")));
        assertEquals("150.26", PayuSign.confirmationValue(bd("150.26")));
        assertEquals("150.25", PayuSign.confirmationValue(bd("150.25"))); // la respuesta daria 150.2
        assertEquals("150.1", PayuSign.confirmationValue(bd("150.10")));
        assertEquals("150.12", PayuSign.confirmationValue(bd("150.12")));
        assertEquals("20000.0", PayuSign.confirmationValue(bd("20000")));
        assertEquals("100.0", PayuSign.confirmationValue(bd("100.00")));
        assertEquals("0.05", PayuSign.confirmationValue(bd("0.05")));
    }
    @Test void confirmationVectors() {
        assertEquals("1d95778a651e11a0ab93c2169a519cd6", d(Algo.MD5, PayuSign.confirmationMessage(K, "508029", "TestPayU05", bd("150.26"), "USD", 4), K));
        assertEquals("65fb2b3452572784e23e7d6480359fd2507c54dd285ca3c4dceffb8764cfb66f", d(Algo.HMAC_SHA256, PayuSign.confirmationMessage(K, "508029", "PayUTest01", bd("150.00"), "USD", 4), "test123"));
        assertEquals("7770a7933b90570a078fcacce1790eb13079cdf8f8a6e900b79f4f5eb96b8024", d(Algo.HMAC_SHA256, PayuSign.confirmationMessage(K, "508029", "PayUTest01", bd("150.25"), "USD", 4), "test123"));
    }
    /** HALLAZGO: la pagina heredada publica b607a2c2... para ...~TestPayU04~150.0~USD~6, pero el MD5 real es df67936f...: NO se usa como vector. */
    @Test void erroneousOfficialConfirmationVectorIsNotUsed() {
        String msg = PayuSign.confirmationMessage(K, "508029", "TestPayU04", bd("150.00"), "USD", 6);
        assertEquals(K + "~508029~TestPayU04~150.0~USD~6", msg);
        String real = d(Algo.MD5, msg, K);
        assertEquals("df67936f918887b2aa31688a77a10fe1", real);
        assertNotEquals("b607a2c2fa100e0947b206d41864fb86", real);
    }
    @Test void paymentsApiSignature() { // ejemplo oficial de SUBMIT_TRANSACTION: 65000 COP -> 1d6c33aed575c4974ad5c0be7c6a1c87
        String ref = "PRODUCT_TEST_2021-06-23T19:59:43.229Z";
        var c = PayuSign.paymentsMessages(K, "508029", ref, bd("65000"), "COP");
        assertTrue(PayuSign.matchesAny(Algo.MD5, c, K, "1d6c33aed575c4974ad5c0be7c6a1c87"));
        assertTrue(PayuSign.matchesAny(Algo.MD5, c, K, "1D6C33AED575C4974AD5C0BE7C6A1C87"));
        assertTrue(PayuSign.matchesAny(Algo.MD5, PayuSign.paymentsMessages(K, "508029", ref, bd("65000.00"), "COP"), K, "1d6c33aed575c4974ad5c0be7c6a1c87"));
        assertFalse(PayuSign.matchesAny(Algo.MD5, PayuSign.paymentsMessages(K, "508029", ref, bd("65001"), "COP"), K, "1d6c33aed575c4974ad5c0be7c6a1c87"));
        // formatos de los SDK oficiales (Java "###.00"): tambien se aceptan para el MISMO valor
        assertTrue(PayuSign.matchesAny(Algo.MD5, c, K, d(Algo.MD5, K + "~508029~" + ref + "~65000.00~COP", K)));
        // un valor con centavos nunca se acepta redondeado
        var cents = PayuSign.paymentsMessages(K, "508029", ref, bd("65000.40"), "COP");
        assertFalse(PayuSign.matchesAny(Algo.MD5, cents, K, "1d6c33aed575c4974ad5c0be7c6a1c87"));
        assertEquals(List.of(K + "~508029~" + ref + "~65000.4~COP", K + "~508029~" + ref + "~65000.40~COP"), cents);
    }
    @Test void algoSelection() {
        assertEquals(Algo.MD5, Algo.parse(null)); assertEquals(Algo.SHA, Algo.parse("sha")); assertEquals(Algo.HMAC_SHA256, Algo.parse("HMAC-SHA256"));
        assertNull(Algo.parse("MD4")); assertEquals(Algo.SHA256, PayuSign.algoByLength("a".repeat(64))); assertNull(PayuSign.algoByLength("abc"));
    }
    @Test void matchesAnyRejectsNullAndWrong() {
        var c = List.of("x");
        assertFalse(PayuSign.matchesAny(Algo.MD5, c, K, null)); assertFalse(PayuSign.matchesAny(Algo.MD5, c, K, "00"));
        assertTrue(PayuSign.matchesAny(Algo.MD5, c, K, d(Algo.MD5, "x", K)));
    }
}
