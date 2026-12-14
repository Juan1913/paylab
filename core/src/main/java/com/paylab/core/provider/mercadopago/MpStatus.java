package com.paylab.core.provider.mercadopago;

/** Traduccion estado canonico del nucleo -> (status, status_detail) de Mercado Pago. Funciones puras. */
final class MpStatus {
    private MpStatus() {}
    record Pay(String status, String detail) {}

    /**
     * @param sessionStatus estado canonico de la sesion
     * @param attemptResult resultado del ultimo intento con tarjeta (approved, declined, error, threeds_required, blocked...) o null
     * @param responseCode  codigo del adquirente del ultimo intento (05, 51, 54, 91, 96, FR, 3F...) o null
     */
    static Pay map(String sessionStatus, String attemptResult, String responseCode, boolean cancelledByCollector) {
        switch (sessionStatus) {
            case "APPROVED": return new Pay("approved", "accredited");
            case "DECLINED": return new Pay("rejected", declineDetail(responseCode));
            case "EXPIRED": return new Pay("cancelled", "expired");
            case "CANCELLED": return new Pay("cancelled", cancelledByCollector ? "by_collector" : "by_payer");
            case "ERROR": return new Pay("rejected", "cc_rejected_max_attempts");
            case "THREEDS_REQUIRED": return new Pay("pending", "pending_challenge");
            case "PENDING_AUTH": return new Pay("in_process", "pending_contingency");
            default: // CREATED: sin intento = esperando pago; emisor no disponible (91/96) = en proceso, se puede reintentar
                return "error".equals(attemptResult) ? new Pay("in_process", "pending_contingency") : new Pay("pending", "pending_waiting_payment");
        }
    }

    /**
     * Decision de laboratorio: el adquirente simulado solo distingue estos codigos; el resto cae en other_reason.
     * 3F (OTP 3DS fallido) -> other_reason: la lista oficial no trae un sufijo "3ds_challenge" verificado.
     */
    static String declineDetail(String code) {
        if (code == null) return "cc_rejected_other_reason";
        return switch (code) {
            case "51" -> "cc_rejected_insufficient_amount";
            case "54" -> "cc_rejected_bad_filled_date";
            case "FR" -> "cc_rejected_high_risk";
            default -> "cc_rejected_other_reason"; // 05, 3F, 14...
        };
    }

    /** payment_method_id de MP para la marca canonica. */
    static String methodId(String brand) {
        if (brand == null) return null;
        return switch (brand) { case "mastercard" -> "master"; case "visa" -> "visa"; case "amex" -> "amex"; default -> brand; };
    }
}
