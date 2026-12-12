package com.elioo.appointment.core.idempotency;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.LinkedHashMap;
import java.util.Map;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import tools.jackson.databind.json.JsonMapper;

/** The request fingerprint (P44): the same request hashes the same, whatever the JSON key order. */
@DisplayName("RequestFingerprint")
class RequestFingerprintTest {

    private final RequestFingerprint fingerprint = new RequestFingerprint(JsonMapper.builder().build());

    private record Body(String b, int a) { }

    @Test
    @DisplayName("the same inputs give the same hash")
    void sameInputsSameHash() {
        assertThat(fingerprint.of("POST", "/api/v1/x", Map.of(), Map.of("a", 1)))
                .isEqualTo(fingerprint.of("POST", "/api/v1/x", Map.of(), Map.of("a", 1)));
    }

    @Test
    @DisplayName("property and map-key order and formatting do not matter")
    void keyOrderAndFormattingDoNotMatter() {
        Map<String, Object> reordered = new LinkedHashMap<>();
        reordered.put("b", "two");
        reordered.put("a", 1);

        assertThat(fingerprint.of("POST", "/api/v1/x", Map.of(), new Body("two", 1)))
                .isEqualTo(fingerprint.of("POST", "/api/v1/x", Map.of(), reordered));
    }

    @Test
    @DisplayName("a changed path variable changes the hash")
    void pathVariableChangesTheHash() {
        assertThat(fingerprint.of("PUT", "/api/v1/x/{id}", Map.of("id", "1"), Map.of()))
                .isNotEqualTo(fingerprint.of("PUT", "/api/v1/x/{id}", Map.of("id", "2"), Map.of()));
    }

    @Test
    @DisplayName("a changed route pattern changes the hash")
    void routePatternChangesTheHash() {
        assertThat(fingerprint.of("POST", "/api/v1/x", Map.of(), Map.of()))
                .isNotEqualTo(fingerprint.of("POST", "/api/v1/y", Map.of(), Map.of()));
    }

    @Test
    @DisplayName("a changed method changes the hash")
    void methodChangesTheHash() {
        assertThat(fingerprint.of("POST", "/api/v1/x", Map.of(), Map.of()))
                .isNotEqualTo(fingerprint.of("PUT", "/api/v1/x", Map.of(), Map.of()));
    }

    @Test
    @DisplayName("matches SHA-256 of the method, route, path variables and command, newline-joined")
    void knownVector() {
        // printf '%s' $'POST\n/api/v1/x/{id}\n{"id":"7"}\n{"a":"x","b":1}' | shasum -a 256
        assertThat(fingerprint.of("POST", "/api/v1/x/{id}", Map.of("id", "7"), Map.of("b", 1, "a", "x")))
                .isEqualTo("c911eba0533ca0394893fd38ab9fd3b92384ab1a60c39e88e5f1a227a9e23941");
    }
}
