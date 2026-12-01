package com.elioo.appointment.core.filters;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

/** A client's trace id reaches the logs only if it is safe (GUIDE §7, decided: D18). */
@DisplayName("TraceIds")
class TraceIdsTest {

    @Test
    @DisplayName("keeps a valid id: letters, digits and dashes, 64 at most")
    void keepsAValidId() {
        assertThat(TraceIds.acceptOrNew("local-4bf92f35-77b3")).isEqualTo("local-4bf92f35-77b3");
        assertThat(TraceIds.acceptOrNew("a".repeat(64))).isEqualTo("a".repeat(64));
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {"a\r\nINFO forged line", "has space", "ид", "x;drop", "  "})
    @DisplayName("replaces hostile or empty input with a new 32-hex id")
    void replacesHostileInput(String candidate) {
        String id = TraceIds.acceptOrNew(candidate);

        assertThat(id).matches("[0-9a-f]{32}").isNotEqualTo(candidate);
    }

    @Test
    @DisplayName("replaces an id one character too long")
    void replacesTooLong() {
        assertThat(TraceIds.acceptOrNew("a".repeat(65))).matches("[0-9a-f]{32}");
    }
}
