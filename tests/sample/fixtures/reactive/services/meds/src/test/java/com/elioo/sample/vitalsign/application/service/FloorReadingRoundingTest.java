package com.elioo.sample.vitalsign.application.service;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

@DisplayName("FloorReadingRounding")
class FloorReadingRoundingTest {

    private final FloorReadingRounding rounding = new FloorReadingRounding();

    @Nested
    @DisplayName("round()")
    class Round {

        @Test
        @DisplayName("a half rounds down")
        void halfRoundsDown() {
            assertThat(rounding.round(new BigDecimal("72.45"))).isEqualByComparingTo("72.4");
        }

        @Test
        @DisplayName("an exact tenth stays as it is")
        void exactTenthStays() {
            assertThat(rounding.round(new BigDecimal("72.40"))).isEqualByComparingTo("72.4");
        }
    }
}
