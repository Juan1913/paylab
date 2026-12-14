package com.paylab.core.provider.mercadopago;

/** Error con el formato de Mercado Pago: {message, error, status, cause:[{code, description}]}. */
class MpException extends RuntimeException {
    final int status; final String error; final Integer causeCode;
    MpException(int status, String error, String message, Integer causeCode) { super(message); this.status = status; this.error = error; this.causeCode = causeCode; }
    static MpException bad(String error, String message, int code) { return new MpException(400, error, message, code); }
    static MpException notFound() { return new MpException(404, "not_found", "Payment not found", 2000); }
}
