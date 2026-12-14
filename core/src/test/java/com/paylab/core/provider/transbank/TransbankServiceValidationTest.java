package com.paylab.core.provider.transbank;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.paylab.core.config.Props;
import com.paylab.core.merchant.Merchant;
import com.paylab.core.merchant.MerchantRepo;
import com.paylab.core.provider.ProviderRefs;
import com.paylab.core.session.SessionService;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;

/** Validaciones de entrada (ocurren antes de tocar la BD). El ejemplo de la referencia oficial sirve de cuerpo valido. */
class TransbankServiceValidationTest {
    private final TransbankService svc = new TransbankService(mock(SessionService.class), mock(ProviderRefs.class), mock(JdbcClient.class),
            new ObjectMapper(), mock(Props.class), mock(MerchantRepo.class), null);
    private final Merchant m = new Merchant("mer_tbk_597900000001", "x", null, null, "http://x", "", "localhost", "transbank", "597900000001", null);
    private static final String JSON = "application/json";
    private static byte[] b(String s) { return s.getBytes(StandardCharsets.UTF_8); }
    private TbkException create(String body, String ct) { return assertThrows(TbkException.class, () -> svc.create(m, b(body), ct)); }

    @Test void malformedAndWrongShapeIs400() {
        assertEquals(400, create("{", JSON).status);
        assertEquals(400, create("[]", JSON).status);
        assertEquals(400, create("\"x\"", JSON).status);
        assertEquals(400, create("{\"buy_order\":\"a\",\"buy_order\":\"b\"}", JSON).status);   // clave duplicada
        assertEquals(400, create("{} basura", JSON).status);
        assertEquals(400, create("{\"buy_order\":\"o\",\"session_id\":\"s\",\"amount\":1,\"return_url\":\"http://localhost/r\",\"extra\":1}", JSON).status);
        assertEquals(400, assertThrows(TbkException.class, () -> svc.create(m, null, JSON)).status);
    }
    @Test void wrongContentTypeIs415() {
        assertEquals(415, create("{}", "text/plain").status);
        assertEquals(415, create("{}", null).status);
    }
    @Test void missingOrInvalidFieldsAre422() {
        String ok = "\"buy_order\":\"ordenCompra12345678\",\"session_id\":\"sesion1234557545\",\"return_url\":\"http://localhost/r\"";
        assertEquals("amount is required", create("{" + ok + "}", JSON).getMessage());
        assertEquals(422, create("{" + ok + ",\"amount\":10000.5}", JSON).status);      // CLP entero
        assertEquals(422, create("{" + ok + ",\"amount\":\"10000\"}", JSON).status);    // tipo
        assertEquals(422, create("{" + ok + ",\"amount\":0}", JSON).status);
        assertEquals(422, create("{" + ok + ",\"amount\":-1}", JSON).status);
        assertEquals(422, create("{" + ok + ",\"amount\":1e3}", JSON).status);
        assertEquals(422, create("{" + ok + ",\"amount\":100000000}", JSON).status);
        assertEquals(422, create("{\"session_id\":\"s\",\"amount\":1,\"return_url\":\"http://localhost/r\"}", JSON).status);
        assertEquals("Invalid value for buy_order", create("{\"buy_order\":\"" + "a".repeat(27) + "\",\"session_id\":\"s\",\"amount\":1,\"return_url\":\"http://localhost/r\"}", JSON).getMessage());
        assertEquals("Invalid value for return_url", create("{\"buy_order\":\"o\",\"session_id\":\"s\",\"amount\":1,\"return_url\":\"http://localhost/" + "r".repeat(260) + "\"}", JSON).getMessage());
        assertEquals("Invalid value for session_id", create("{\"buy_order\":\"o\",\"session_id\":\"" + "s".repeat(62) + "\",\"amount\":1,\"return_url\":\"http://localhost/r\"}", JSON).getMessage());
    }
    @Test void tokenFormatChecked() {
        assertEquals(422, assertThrows(TbkException.class, () -> svc.commit(m, "corto")).status);
        assertEquals(422, assertThrows(TbkException.class, () -> svc.status(m, "../../etc")).status);
    }
}
