package com.paylab.core.provider;

import java.util.Map;

/** Evento canonico a notificar. {@code session} es la instantanea de la sesion al momento del evento. */
public record NotificationEvent(String id, String type, long created, Map<String, Object> session) {
    public String sessionId() { return String.valueOf(session.get("id")); }
    public String status() { return String.valueOf(session.get("status")); }
    public String reference() { return String.valueOf(session.get("reference")); }
    public long amount() { return ((Number) session.get("amount")).longValue(); }
    public String currency() { return String.valueOf(session.get("currency")); }
}
