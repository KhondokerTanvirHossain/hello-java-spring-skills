package com.elioo.appointment.core.idempotency;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Map;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.elioo.appointment.core.util.exception.AppException;
import com.elioo.appointment.core.validation.ErrorCode;

import tools.jackson.databind.json.JsonMapper;

/** The Idempotency-Key header (P44): 1-255 of {@code [A-Za-z0-9_-]}; a bad one is a 400, never a 500. */
@DisplayName("IdempotencyKey")
class IdempotencyKeyTest {

    private static final RequestFingerprint FINGERPRINTS = new RequestFingerprint(JsonMapper.builder().build());

    private static void assertRefused(String raw, ErrorCode code, String details) {
        assertThatThrownBy(() -> IdempotencyKey.checkHeader(raw))
                .isInstanceOfSatisfying(AppException.class, e -> {
                    assertThat(e.getErrorCode()).isEqualTo(code);
                    assertThat(e.getDetails()).isEqualTo(details);
                });
    }

    @Test
    @DisplayName("a missing header is FIELD_REQUIRED")
    void missingHeaderIsFieldRequired() {
        assertRefused(null, ErrorCode.FIELD_REQUIRED, "Missing header: Idempotency-Key");
    }

    @Test
    @DisplayName("a present but empty header is FIELD_INVALID, not missing")
    void emptyHeaderIsFieldInvalid() {
        assertRefused("", ErrorCode.FIELD_INVALID, "Invalid header: Idempotency-Key");
    }

    @Test
    @DisplayName("a header with a space is FIELD_INVALID")
    void headerWithASpaceIsFieldInvalid() {
        assertRefused("a b", ErrorCode.FIELD_INVALID, "Invalid header: Idempotency-Key");
    }

    @Test
    @DisplayName("256 characters is FIELD_INVALID")
    void header256CharsIsFieldInvalid() {
        assertRefused("a".repeat(256), ErrorCode.FIELD_INVALID, "Invalid header: Idempotency-Key");
    }

    @Test
    @DisplayName("255 characters is accepted")
    void header255CharsIsAccepted() {
        String raw = "a".repeat(255);

        assertThat(IdempotencyKey.checkHeader(raw)).isEqualTo(raw);
    }

    @Test
    @DisplayName("a UUID and underscores are accepted")
    void uuidAndUnderscoreAreAccepted() {
        assertThat(IdempotencyKey.checkHeader("0b0e2a52-6c4f-4a8e-9a53-1f6d3e2c9a10")).isNotBlank();
        assertThat(IdempotencyKey.checkHeader("order_42-retry")).isEqualTo("order_42-retry");
    }

    @Test
    @DisplayName("the fingerprint is refused until a command is set")
    void fingerprintBeforeCommandIsRefused() {
        IdempotencyKey key = IdempotencyKey.of("sub-1", "k1", "POST", "/api/v1/x", Map.of(), FINGERPRINTS);

        assertThatThrownBy(key::fingerprint).isInstanceOf(IllegalStateException.class);
    }

    @Test
    @DisplayName("withCommand sets the fingerprint and keeps the scope and key")
    void withCommandSetsTheFingerprintAndKeepsScopeAndKey() {
        IdempotencyKey key = IdempotencyKey.of("sub-1", "k1", "POST", "/api/v1/x/{id}", Map.of("id", "7"), FINGERPRINTS);

        IdempotencyKey withCommand = key.withCommand(Map.of("a", "x"));

        assertThat(withCommand.scope()).isEqualTo("sub-1");
        assertThat(withCommand.key()).isEqualTo("k1");
        assertThat(withCommand.fingerprint())
                .isEqualTo(FINGERPRINTS.of("POST", "/api/v1/x/{id}", Map.of("id", "7"), Map.of("a", "x")));
    }
}
