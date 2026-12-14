package com.paylab.core.provider.transbank;

/** Error con el formato del proveedor: HTTP {status} y cuerpo {"error_message": "..."} [DOC]. */
public class TbkException extends RuntimeException {
    public final int status;
    public TbkException(int status, String message) { super(message); this.status = status; }
}
