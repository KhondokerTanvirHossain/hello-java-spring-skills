package com.elioo.gateway.route;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class ApiPathTest {

    @Test
    void parsesTheFourParts() {
        assertThat(ApiPath.parse("/api/v2/appointment/patient/bookings/3f9c"))
                .contains(new ApiPath(2, "appointment", "patient", "bookings/3f9c"));
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "/api/v2/appointment/patient",
        "/api/x/appointment/patient/a",
        "/api/v0/appointment/patient/a",
        "/api/v2/Appointment/patient/a",
        "/api/v2/a/patient/..%2F..%2Fx",
        "/api/v2/a/patient/x;y",
        "/api/v2/a/patient/../x",
        "/api/v2//a/patient/x",
        "/api/v2/a/patient/x\\y",
        "/api/v2/a/patient/x%2fy",
        "/api/v2/a/patient/%2E/y",
        "/api/v2/a/patient/x%5Cy"
    })
    void refusesWhatIsNotAnApiPath(String path) {
        assertThat(ApiPath.parse(path)).isEmpty();
    }

    @Test
    void nullIsNotAnApiPath() {
        assertThat(ApiPath.parse(null)).isEmpty();
    }

    @Test
    void publicRoleIsPublic() {
        assertThat(ApiPath.parse("/api/v1/appointment/public/slots").orElseThrow().isPublic()).isTrue();
        assertThat(ApiPath.parse("/api/v1/appointment/patient/slots").orElseThrow().isPublic()).isFalse();
    }
}
