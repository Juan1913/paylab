package com.paylab.core.provider;

import java.util.Map;

/** Peticion HTTP saliente ya armada por el perfil (URL, cuerpo exacto y cabeceras, incluida la firma). */
public record Notification(String url, String body, Map<String, String> headers) {}
