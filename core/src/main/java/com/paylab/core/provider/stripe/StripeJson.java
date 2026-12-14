package com.paylab.core.provider.stripe;

import com.fasterxml.jackson.core.JsonGenerator;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.Map;

/**
 * Serializacion propia del perfil: el ObjectMapper de Spring esta configurado con non_null (descartaria los
 * {@code "url": null} que Stripe SI envia) y aqui el cuerpo debe ser exacto porque se firma. Todo el JSON sale en ASCII
 * (escapes \\uXXXX) para que los bytes firmados no dependan del charset de transporte.
 */
public final class StripeJson {
    private static final ObjectMapper M = new ObjectMapper().configure(JsonGenerator.Feature.ESCAPE_NON_ASCII, true);
    private StripeJson() {}
    public static String write(Object o) {
        try { return M.writeValueAsString(o); } catch (JsonProcessingException e) { throw new IllegalStateException(e); }
    }
    public static Map<String, Object> readMap(String s) {
        try { return M.readValue(s, new TypeReference<Map<String, Object>>() {}); } catch (JsonProcessingException e) { throw new IllegalStateException(e); }
    }
    public static java.util.List<Map<String, Object>> readList(String s) {
        try { return M.readValue(s, new TypeReference<java.util.List<Map<String, Object>>>() {}); } catch (JsonProcessingException e) { throw new IllegalStateException(e); }
    }
}
