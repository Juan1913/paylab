package com.paylab.core.provider.transbank;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.paylab.core.provider.ProviderRefs;
import com.paylab.core.provider.Redirect;
import com.paylab.core.session.SessionRow;
import java.time.OffsetDateTime;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

class TransbankAdapterTest {
    private static final String TOKEN = "ab".repeat(32);
    private static SessionRow s(String status) {
        return new SessionRow("ses_1", "mer_1", "ordenCompra12345678", 10000, "CLP", status, "http://localhost/retorno", null, OffsetDateTime.now(), OffsetDateTime.now());
    }
    private static TransbankAdapter adapter() {
        ProviderRefs refs = mock(ProviderRefs.class);
        when(refs.forSession("transbank", "token", "ses_1")).thenReturn(Optional.of(new ProviderRefs.Ref("transbank", "token", TOKEN, "ses_1", "mer_1",
                Map.of("buy_order", "ordenCompra12345678", "session_id", "sesion1234557545"))));
        return new TransbankAdapter(refs);
    }
    @Test void profileAndNoWebhook() {
        var a = adapter();
        assertEquals("transbank", a.profile());
        assertNull(a.buildNotification(null, Map.of(), null, 1));
        assertEquals(0, a.retryBackoffSeconds().length);
    }
    @Test void normalFlowCarriesOnlyTokenWs() {
        for (String st : new String[]{"APPROVED", "DECLINED"}) {
            Redirect r = adapter().redirectAfter(null, s(st), Map.of());
            assertEquals(Map.of("token_ws", TOKEN), r.params());       // el estado NO viaja en la URL
            assertEquals("GET", r.method());
            assertFalse(r.toUrl().contains("APPROVED"));
        }
    }
    @Test void abandonFlow() {
        Redirect r = adapter().redirectAfter(null, s("CANCELLED"), Map.of());
        assertEquals(Map.of("TBK_TOKEN", TOKEN, "TBK_ID_SESION", "sesion1234557545", "TBK_ORDEN_COMPRA", "ordenCompra12345678"), r.params());
        assertFalse(r.params().containsKey("token_ws"));
    }
    @Test void timeoutFlowHasNoToken() {
        Redirect r = adapter().redirectAfter(null, s("EXPIRED"), Map.of());
        assertEquals(Map.of("TBK_ID_SESION", "sesion1234557545", "TBK_ORDEN_COMPRA", "ordenCompra12345678"), r.params());
        assertFalse(r.toUrl().contains(TOKEN));
    }
    @Test void formErrorFlowHasAllFour() {
        Redirect r = adapter().redirectAfter(null, s("ERROR"), Map.of());
        assertEquals(4, r.params().size());
        assertEquals(TOKEN, r.params().get("token_ws")); assertEquals(TOKEN, r.params().get("TBK_TOKEN"));
    }
    @Test void provisioningRefusesPublishedCredentials() {
        // el alta lee el entorno real; aqui solo se comprueba la regla pura que usa
        assertTrue(TbkRules.isPublishedIntegrationCredential("597055555532", "lab_tbk_" + "a".repeat(40)));
    }
}
