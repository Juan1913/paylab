package com.paylab.core.provider.transbank;

import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Reglas puras (sin Spring ni BD) del contrato Webpay Plus REST v1.2. Ver docs/providers/transbank.md.
 * Marcado [DOC] = fuente oficial; [LAB] = decision de laboratorio explicita.
 */
public final class TbkRules {
    private TbkRules() {}

    public static final String PROFILE = "transbank";
    public static final String TOKEN_KIND = "token";

    /** [DOC] buy_order: max 26, letras, numeros y |_=&%.,~:/?[+!@()>- , sin acentos. */
    private static final Pattern BUY_ORDER = Pattern.compile("[A-Za-z0-9|_=&%.,~:/?\\[+!@()>\\-]{1,26}");
    /** [DOC] session_id max 61. [LAB] ASCII imprimible, sin controles. */
    private static final Pattern SESSION_ID = Pattern.compile("[\\x20-\\x7E]{1,61}");
    /** [DOC] token de 64 caracteres. [LAB] hex en minuscula de 32 bytes aleatorios. */
    private static final Pattern TOKEN = Pattern.compile("[0-9a-f]{64}");
    private static final Pattern COMMERCE_CODE = Pattern.compile("[0-9]{12}");

    public static final long MAX_AMOUNT = 99_999_999L; // [LAB] limite del nucleo (SessionService)
    public static final int RETURN_URL_MAX = 256;       // [DOC]
    public static final long TOKEN_TTL_MS = 5 * 60_000L; // [DOC] vigencia del token: 5 minutos
    public static final long STATUS_WINDOW_MS = 7 * 86_400_000L; // [DOC] consulta de estado: 7 dias desde la creacion
    public static final long NULLIFY_WINDOW_MS = 90 * 86_400_000L; // [DOC] anulacion: 90 dias desde la venta
    public static final long CAPTURE_WINDOW_MS = 7 * 86_400_000L;  // [DOC] captura diferida: 7 dias

    /** Estados de la transaccion [DOC]. */
    public static final Set<String> STATES = Set.of("INITIALIZED", "AUTHORIZED", "REVERSED", "FAILED", "NULLIFIED", "PARTIALLY_NULLIFIED", "CAPTURED");

    public static boolean validBuyOrder(String s) { return s != null && BUY_ORDER.matcher(s).matches(); }
    public static boolean validSessionId(String s) { return s != null && SESSION_ID.matcher(s).matches(); }
    public static boolean validToken(String s) { return s != null && TOKEN.matcher(s).matches(); }
    public static boolean validCommerceCode(String s) { return s != null && COMMERCE_CODE.matcher(s).matches(); }

    /** Codigos de comercio / llave publicados por Transbank para integracion: el lab se niega a usarlos (solo son de referencia). */
    public static boolean isPublishedIntegrationCredential(String code, String secret) {
        return (code != null && code.startsWith("59705555"))
                || (secret != null && secret.equalsIgnoreCase("579B532A7440BB0C9079DED94D31EA1615BACEB56610332264630D42D0A36B1C"));
    }

    // ---- Formatos de fecha [DOC] ----
    private static final DateTimeFormatter TX_DATE = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'").withZone(ZoneOffset.UTC);
    private static final DateTimeFormatter AUTH_DATE = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss'Z'").withZone(ZoneOffset.UTC);
    private static final DateTimeFormatter ACCOUNTING = DateTimeFormatter.ofPattern("MMdd").withZone(ZoneId.of("America/Santiago"));
    /** transaction_date: ISO 8601 con milisegundos, ej. 2019-05-22T16:41:21.063Z. */
    public static String transactionDate(long ms) { return TX_DATE.format(Instant.ofEpochMilli(ms)); }
    /** authorization_date de reversa/captura: ISO 8601 sin milisegundos. */
    public static String authorizationDate(long ms) { return AUTH_DATE.format(Instant.ofEpochMilli(ms)); }
    /** accounting_date: MMDD ([LAB] hora de Chile). */
    public static String accountingDate(long ms) { return ACCOUNTING.format(Instant.ofEpochMilli(ms)); }

    // ---- Codigos ----
    /**
     * response_code de rechazo, nivel 1 [DOC]: -1 datos, -2 procesamiento, -3 transaccion, -4 rechazo emisor, -5 posible fraude.
     * [LAB] mapeo desde los codigos del adquirente simulado / motivos del nucleo.
     */
    public static int rejectionCode(String acquirerCode, String attemptResult, String sessionStatus) {
        if ("ERROR".equals(sessionStatus)) return -3;
        if (acquirerCode == null) return -1;
        return switch (acquirerCode) {
            case "05", "51", "54", "3F" -> -4;
            case "14" -> -2;
            case "FR" -> -5;
            case "91", "96" -> -3;
            default -> -1;
        };
    }

    /** vci: no debe ser validado por el comercio [DOC]. [LAB] TSY con desafio OK, TSN con desafio fallido, NP sin 3DS. */
    public static String vci(String threeDs) {
        if ("challenge_ok".equals(threeDs)) return "TSY";
        if ("challenge_failed".equals(threeDs)) return "TSN";
        return "NP";
    }

    /**
     * payment_type_code [DOC]: VD debito, VN normal, VC cuotas, SI/S2/NC sin interes, VP prepago.
     * [LAB] sin cuotas; las tarjetas de integracion publicadas Redcompra se tratan como debito y las prepago como VP.
     */
    private static final Map<String, String> TYPE_BY_BIN_LAST4 = Map.of(
            "405188:7763", "VD",
            "451134:7060", "VD",
            "518600:3829", "VD",
            "405188:6590", "VP",
            "518617:9480", "VP");
    public static String paymentType(String bin, String last4) {
        return TYPE_BY_BIN_LAST4.getOrDefault(bin + ":" + last4, "VN");
    }
    public static boolean allowsPartialNullification(String paymentType) { return "VN".equals(paymentType); } // cuotas: solo anulacion total [DOC cod. 53]

    // ---- Reversa / anulacion ----
    /** Resultado de decidir un refund: tipo (REVERSED|NULLIFIED) o mensaje de error 422. */
    public record RefundDecision(String type, String error) {
        public boolean ok() { return error == null; }
    }
    /**
     * Reglas [PROD][DOC]: reversa si &lt; reverseWindowMs desde la confirmacion y es por el monto total; si no, anulacion (hasta 90 dias).
     * Debito/prepago solo admiten reversa. Con cuotas no hay anulacion parcial. Mensajes en ingles (el API real devuelve
     * {"error_message": "..."}; "Amount to refund is bigger than authorized" y "Debit or prepaid transactions only allow reverses,
     * not nullifications." son textos observados en issues de repos oficiales; el resto es [LAB]).
     * @param status estado actual (AUTHORIZED, PARTIALLY_NULLIFIED, CAPTURED...); balance = saldo anulable; authorized = monto original
     * @param deferredPending comercio de captura diferida con la captura aun pendiente (solo admite reversa total)
     */
    public static RefundDecision decideRefund(String status, long authorized, long balance, String paymentType,
                                              long committedMs, long nowMs, long amount, long reverseWindowMs, boolean deferredPending) {
        if (!Set.of("AUTHORIZED", "PARTIALLY_NULLIFIED", "CAPTURED").contains(status)) {
            if ("NULLIFIED".equals(status) || "REVERSED".equals(status)) return err("Transaction already nullified");
            return err("Transaction is not authorized");
        }
        if (amount < 1) return err("Invalid value for amount");
        if (amount > balance) return err("Amount to refund is bigger than authorized");
        boolean fullFromStart = status.equals("AUTHORIZED") && balance == authorized;
        if (deferredPending) {
            if (amount != authorized) return err("Partial reverse is not allowed before capture");
            return new RefundDecision("REVERSED", null);
        }
        if (fullFromStart && amount == authorized && nowMs - committedMs < reverseWindowMs) return new RefundDecision("REVERSED", null);
        if (nowMs - committedMs > NULLIFY_WINDOW_MS) return err("Nullification period exceeded");
        if ("VD".equals(paymentType) || "VP".equals(paymentType)) return err("Debit or prepaid transactions only allow reverses, not nullifications.");
        if (amount < balance && !allowsPartialNullification(paymentType)) return err("Partial nullification is not allowed for transactions with installments");
        return new RefundDecision("NULLIFIED", null);
    }
    private static RefundDecision err(String m) { return new RefundDecision(null, m); }
}
