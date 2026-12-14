package com.paylab.core.provider.transbank;

import com.paylab.core.merchant.Merchant;
import com.paylab.core.provider.*;
import com.paylab.core.session.SessionRow;
import com.paylab.core.util.Crypto;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.stereotype.Component;

/**
 * Perfil Transbank Webpay Plus REST v1.2 (laboratorio, sin marca). No hay webhook documentado: buildNotification devuelve null
 * y el comercio confirma con commit/status. Credenciales de comercio: TRANSBANK_n_COMMERCE_CODE / TRANSBANK_n_SECRET (lab_tbk_...).
 */
@Component
public class TransbankAdapter implements ProviderAdapter {
    private final ProviderRefs refs;
    /** [DOC] normal: GET desde la API 1.1 (paso 9). [DOC] abandono: GET en produccion, POST en integracion. Ambos configurables. */
    private final boolean normalPost, abortPost;
    public TransbankAdapter(ProviderRefs refs) {
        this.refs = refs;
        normalPost = "POST".equalsIgnoreCase(System.getenv("TRANSBANK_RETURN_METHOD"));
        abortPost = "POST".equalsIgnoreCase(System.getenv("TRANSBANK_ABORT_METHOD"));
    }
    @Override public String profile() { return TbkRules.PROFILE; }

    @Override
    public void provision(MerchantProvisioner p) {
        for (int n = 1; n <= 9; n++) {
            String pre = "TRANSBANK_" + n + "_", code = System.getenv(pre + "COMMERCE_CODE"), secret = System.getenv(pre + "SECRET");
            if (code == null || code.isBlank()) continue;
            if (!TbkRules.validCommerceCode(code)) throw new IllegalStateException(pre + "COMMERCE_CODE debe tener 12 digitos");
            if (secret == null || !secret.startsWith("lab_tbk_") || secret.length() < 40)
                throw new IllegalStateException(pre + "SECRET debe empezar por lab_tbk_ (min. 40 caracteres)");
            if (TbkRules.isPublishedIntegrationCredential(code, secret))
                throw new IllegalStateException(pre + ": no se aceptan credenciales de integracion publicadas por Transbank");
            String url = System.getenv().getOrDefault(pre + "WEBHOOK_URL", "http://merchantsim:9200/webhooks/transbank"); // no se usa: no hay webhook
            p.upsert(new MerchantProvisioner.Spec("mer_tbk_" + code, System.getenv().getOrDefault(pre + "NAME", "Comercio Webpay " + n),
                    TbkRules.PROFILE, null, null, code,
                    Map.of("secret_sha256", Crypto.sha256Hex(secret), "deferred", String.valueOf("true".equalsIgnoreCase(System.getenv(pre + "DEFERRED")))),
                    url, System.getenv().getOrDefault(pre + "RETURN_HOSTS", "localhost,merchantsim")));
        }
    }

    /** [DOC] Transbank no documenta webhook: el resultado se consolida con commit y se consulta con status. */
    @Override public Notification buildNotification(Merchant m, Map<String, String> cfg, NotificationEvent ev, int attempt) { return null; }
    @Override public long[] retryBackoffSeconds() { return new long[0]; }

    /**
     * Retorno del navegador al comercio [DOC resumen de flujos]. El estado NO viaja: solo token_ws / TBK_*.
     * normal (aprobado o rechazado): token_ws. timeout: TBK_ID_SESION, TBK_ORDEN_COMPRA (sin token). abandono: TBK_TOKEN + TBK_ID_SESION + TBK_ORDEN_COMPRA.
     * error en formulario: los cuatro.
     */
    @Override
    public Redirect redirectAfter(Merchant m, SessionRow s, Map<String, Object> sessionView) {
        var ref = refs.forSession(TbkRules.PROFILE, TbkRules.TOKEN_KIND, s.id());
        if (ref.isEmpty()) return Redirect.get(s.returnUrl(), new LinkedHashMap<>());
        String token = ref.get().ref(), buy = ref.get().data().getOrDefault("buy_order", ""), sid = ref.get().data().getOrDefault("session_id", "");
        Map<String, String> p = new LinkedHashMap<>();
        switch (s.status()) {
            case "CANCELLED" -> { p.put("TBK_TOKEN", token); p.put("TBK_ID_SESION", sid); p.put("TBK_ORDEN_COMPRA", buy); return abortPost ? Redirect.post(s.returnUrl(), p) : Redirect.get(s.returnUrl(), p); }
            case "EXPIRED" -> { p.put("TBK_ID_SESION", sid); p.put("TBK_ORDEN_COMPRA", buy); return abortPost ? Redirect.post(s.returnUrl(), p) : Redirect.get(s.returnUrl(), p); }
            case "ERROR" -> { p.put("token_ws", token); p.put("TBK_TOKEN", token); p.put("TBK_ID_SESION", sid); p.put("TBK_ORDEN_COMPRA", buy); return abortPost ? Redirect.post(s.returnUrl(), p) : Redirect.get(s.returnUrl(), p); }
            default -> { p.put("token_ws", token); return normalPost ? Redirect.post(s.returnUrl(), p) : Redirect.get(s.returnUrl(), p); }
        }
    }
}
