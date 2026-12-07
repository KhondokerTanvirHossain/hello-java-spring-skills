package com.elioo.appointment.core.filters;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * {@code Trace-Id} is a W3C trace id, and a client's own id reaches the logs only if it is safe
 * (GUIDE §7, accepted: P42).
 */
@DisplayName("TraceIds")
class TraceIdsTest {

    @Test
    @DisplayName("keeps a W3C trace id: 32 lowercase hex, not all zeros")
    void w3cIdIsKept() {
        assertThat(TraceIds.w3cOrNew("4bf92f3577b34da6a3ce929d0e0e4736")).isEqualTo("4bf92f3577b34da6a3ce929d0e0e4736");
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {"00000000000000000000000000000000", "4BF92F3577B34DA6A3CE929D0E0E4736",
        "4bf92f3577b34da6a3ce929d0e0e473", "x\r\nf92f3577b34da6a3ce929d0e0e4736"})
    @DisplayName("replaces anything else with a new 32-hex id")
    void invalidW3cIdIsReplaced(String candidate) {
        assertThat(TraceIds.w3cOrNew(candidate)).matches("[0-9a-f]{32}").isNotEqualTo(candidate);
    }

    @Test
    @DisplayName("keeps a client's id of letters, digits and dashes, 64 at most")
    void clientRequestIdKeepsASafeValue() {
        assertThat(TraceIds.clientRequestId("local-4bf92f35-77b3")).contains("local-4bf92f35-77b3");
        assertThat(TraceIds.clientRequestId("a".repeat(64))).contains("a".repeat(64));
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {"a\r\nINFO forged", "has space", "ид", "x;drop",
        "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"})
    @DisplayName("drops a client's id that is hostile, empty or too long")
    void clientRequestIdDropsHostileInput(String candidate) {
        assertThat(TraceIds.clientRequestId(candidate)).isEmpty();
    }
}
