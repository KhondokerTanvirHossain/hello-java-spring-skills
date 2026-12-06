package com.elioo.gateway.activity;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class RouteMasksTest {

    @Test
    void uuidSegmentBecomesId() {
        assertThat(RouteMasks.mask("/api/v2/appointment/patient/bookings/3f9c1e0a-1b2c-4d5e-8f90-123456789abc"))
                .isEqualTo("/api/v2/appointment/patient/bookings/{id}");
    }

    @Test
    void uppercaseUuidAndDigitsAreMaskedToo() {
        assertThat(RouteMasks.mask("/x/3F9C1E0A-1B2C-4D5E-8F90-123456789ABC/y")).isEqualTo("/x/{id}/y");
        assertThat(RouteMasks.mask("/x/12345/y")).isEqualTo("/x/{id}/y");
    }

    @Test
    void wordsAndVersionsAreUntouched() {
        assertThat(RouteMasks.mask("/api/v2/appointment/patient/bookings"))
                .isEqualTo("/api/v2/appointment/patient/bookings");
        assertThat(RouteMasks.mask("/x/a1b2/")).isEqualTo("/x/a1b2/");
    }

    @Test
    void longPathIsCappedAt512() {
        assertThat(RouteMasks.mask("/" + "a".repeat(2048))).hasSize(512);
    }

    @Test
    void nullIsEmpty() {
        assertThat(RouteMasks.mask(null)).isEmpty();
    }
}
