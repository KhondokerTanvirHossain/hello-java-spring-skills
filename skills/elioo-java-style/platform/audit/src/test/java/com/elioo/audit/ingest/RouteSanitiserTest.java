package com.elioo.audit.ingest;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** The route as it is stored (GUIDE §17; Review Focus 2): no query, no fragment, no raw id segment. */
@DisplayName("RouteSanitiser")
class RouteSanitiserTest {

    @Test
    @DisplayName("a UUID segment becomes {id}")
    void uuidSegmentMasked() {
        RouteSanitiser.Result result = RouteSanitiser.sanitise(
                "/api/v2/appointment/patient/bookings/3f9c2d1e-84b7-7c55-a0e3-6b1d9f4a7c28");

        assertThat(result.route()).isEqualTo("/api/v2/appointment/patient/bookings/{id}");
        assertThat(result.changed()).isTrue();
    }

    @Test
    @DisplayName("an upper-case UUID segment becomes {id}")
    void upperCaseUuidMasked() {
        assertThat(RouteSanitiser.sanitise("/x/3F9C2D1E-84B7-7C55-A0E3-6B1D9F4A7C28/y").route())
                .isEqualTo("/x/{id}/y");
    }

    @Test
    @DisplayName("an all-digit segment becomes {id}")
    void numberSegmentMasked() {
        RouteSanitiser.Result result = RouteSanitiser.sanitise("/x/42/y");

        assertThat(result.route()).isEqualTo("/x/{id}/y");
        assertThat(result.changed()).isTrue();
    }

    @Test
    @DisplayName("a segment that only contains digits or ends in them is kept")
    void otherSegmentsKept() {
        RouteSanitiser.Result result = RouteSanitiser.sanitise("/x/v2");

        assertThat(result.route()).isEqualTo("/x/v2");
        assertThat(result.changed()).isFalse();
        assertThat(RouteSanitiser.sanitise("/x/a1b2/2fa").route()).isEqualTo("/x/a1b2/2fa");
    }

    @Test
    @DisplayName("the query string is dropped")
    void queryDropped() {
        RouteSanitiser.Result result = RouteSanitiser.sanitise("/x?patient=7");

        assertThat(result.route()).isEqualTo("/x");
        assertThat(result.changed()).isTrue();
    }

    @Test
    @DisplayName("the fragment is dropped, and a query after a masked segment goes with it")
    void fragmentAndQueryDropped() {
        assertThat(RouteSanitiser.sanitise("/x/7#top").route()).isEqualTo("/x/{id}");
        assertThat(RouteSanitiser.sanitise("/x/7?a=/9/b#c").route()).isEqualTo("/x/{id}");
    }

    @Test
    @DisplayName("a route the gateway already masked is unchanged")
    void maskedRouteUnchanged() {
        RouteSanitiser.Result result = RouteSanitiser.sanitise("/api/v2/bookings/{id}/cancel");

        assertThat(result.route()).isEqualTo("/api/v2/bookings/{id}/cancel");
        assertThat(result.changed()).isFalse();
    }

    @Test
    @DisplayName("the root and a trailing slash are kept")
    void rootAndTrailingSlashKept() {
        assertThat(RouteSanitiser.sanitise("/").route()).isEqualTo("/");
        assertThat(RouteSanitiser.sanitise("/x/12/").route()).isEqualTo("/x/{id}/");
    }
}
