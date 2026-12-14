package com.paylab.core.provider.placetopay;

/** Error de la API de WebCheckout: codigo HTTP + cuerpo {"status":{FAILED,...}}. Sin trazas ni detalles internos. */
public class PtpException extends RuntimeException {
    public final int http; public final PtpStatus status;
    public PtpException(int http, PtpStatus status) { super(status.message(), null, false, false); this.http = http; this.status = status; }
    /** Validacion de entrada: HTTP 400, reason request_not_valid (formato visto en el OpenAPI oficial). */
    public static PtpException bad(String message) { return new PtpException(400, PtpStatus.failed("request_not_valid", message)); }
    /** Sesion inexistente O de otro comercio: respuesta identica (aislamiento). */
    public static PtpException notFound() { return new PtpException(404, PtpStatus.failed("404", "SESSION NOT FOUND")); }
}
