package com.elioo.sample.vitalsign.application.service;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

@DisplayName("HalfUpReadingRounding")
class HalfUpReadingRoundingTest {

    private final HalfUpReadingRounding rounding = new HalfUpReadingRounding();

    @Nested
    @DisplayName("round()")
    class Round {

        @Test
        @DisplayName("a half rounds up")
        void halfRoundsUp() {
            assertThat(rounding.round(new BigDecimal("72.45"))).isEqualByComparingTo("72.5");
        }

        @Test
        @DisplayName("below a half rounds down")
        void belowHalfRoundsDown() {
            assertThat(rounding.round(new BigDecimal("72.44"))).isEqualByComparingTo("72.4");
        }
    }
}
