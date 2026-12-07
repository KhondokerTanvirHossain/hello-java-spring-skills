package com.elioo.appointment.core.idempotency;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Map;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.MapperFeature;
import tools.jackson.databind.SerializationFeature;
import tools.jackson.databind.json.JsonMapper;

/**
 * The fingerprint of a request (P44): SHA-256 over the method, the route pattern, the resolved
 * path variables and the command, each as canonical JSON (properties sorted alphabetically, map
 * entries by key), so the same request hashes the same whatever the client's key order.
 */
public final class RequestFingerprint {

    private final JsonMapper canonical;

    public RequestFingerprint(JsonMapper jsonMapper) {
        this.canonical = jsonMapper.rebuild()
                .enable(MapperFeature.SORT_PROPERTIES_ALPHABETICALLY)
                // a record's components would otherwise stay in declaration order
                .disable(MapperFeature.SORT_CREATOR_PROPERTIES_FIRST)
                .enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS)
                .build();
    }

    /** Lower-case hex SHA-256 of {@code method\nroutePattern\ncanonical(pathVariables)\ncanonical(command)}. */
    public String of(String method, String routePattern, Map<String, String> pathVariables, Object command) {
        String text = method + "\n" + routePattern + "\n" + json(pathVariables) + "\n" + json(command);
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is not available", e);
        }
    }

    private String json(Object value) {
        try {
            return canonical.writeValueAsString(value);
        } catch (JacksonException e) {
            throw new IllegalArgumentException("The request cannot be fingerprinted", e);
        }
    }
}
