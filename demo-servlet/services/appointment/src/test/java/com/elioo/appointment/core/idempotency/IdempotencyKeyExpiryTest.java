package com.elioo.appointment.core.idempotency;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Duration;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * {@link IdempotencyKeyExpiry} keeps its schedule whatever a run throws (P44): a run that ends in an
 * {@link Error} is logged, and the next interval tries again.
 */
@DisplayName("IdempotencyKeyExpiry")
class IdempotencyKeyExpiryTest {

    @Test
    @DisplayName("a run that throws an Error does not throw it on")
    void anErrorIsNotThrownOn() {
        IdempotencyStore store = mock(IdempotencyStore.class);
        when(store.purgeExpired()).thenThrow(new StackOverflowError()).thenReturn(0);
        IdempotencyKeyExpiry expiry = new IdempotencyKeyExpiry(store, Duration.ofHours(1));

        assertThatCode(expiry::purgeOnce).doesNotThrowAnyException();
        assertThatCode(expiry::purgeOnce).doesNotThrowAnyException();
        verify(store, times(2)).purgeExpired();
    }

    @Test
    @DisplayName("the schedule runs again after a run that threw an Error")
    void theScheduleSurvivesAnError() {
        IdempotencyStore store = mock(IdempotencyStore.class);
        when(store.purgeExpired()).thenThrow(new StackOverflowError()).thenReturn(0);
        IdempotencyKeyExpiry expiry = new IdempotencyKeyExpiry(store, Duration.ofMillis(10));

        expiry.start();
        try {
            verify(store, timeout(5_000).atLeast(2)).purgeExpired();
        } finally {
            expiry.stop();
        }
    }
}
