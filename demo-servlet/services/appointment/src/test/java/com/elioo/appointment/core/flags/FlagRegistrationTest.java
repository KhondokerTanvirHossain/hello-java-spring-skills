package com.elioo.appointment.core.flags;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** The registration document (spec §5.4): the JSON the flags server binds, in a fixed order. */
@DisplayName("FlagRegistration")
class FlagRegistrationTest {

    @Test
    @DisplayName("the JSON has the server's shape")
    void jsonHasTheServersShape() {
        FlagRegistration registration = new FlagRegistration("meds",
                List.of(new FlagRegistration.Route("route.GET./api/v1/meds/patient/readings", true),
                        new FlagRegistration.Route("route.POST./api/v1/meds/patient/readings", false)),
                List.of(new FlagRegistration.Switch("meds.appointment.cancellation", List.of("refund", "plain"),
                        "refund")));

        assertThat(registration.toJson()).isEqualTo("{\"service\":\"meds\",\"routes\":["
                + "{\"flag\":\"route.GET./api/v1/meds/patient/readings\",\"released\":true},"
                + "{\"flag\":\"route.POST./api/v1/meds/patient/readings\",\"released\":false}],"
                + "\"switches\":[{\"name\":\"meds.appointment.cancellation\",\"variants\":[\"plain\",\"refund\"],"
                + "\"default\":\"refund\"}]}");
        assertThat(FlagRegistration.PATH).isEqualTo("/flags/registrations");
    }

    @Test
    @DisplayName("routes are sorted by flag, switches by name and variants alphabetically, each once")
    void sortedAndDistinct() {
        FlagRegistration registration = new FlagRegistration("meds",
                List.of(new FlagRegistration.Route("route.b", true), new FlagRegistration.Route("route.a", false),
                        new FlagRegistration.Route("route.b", true)),
                List.of(new FlagRegistration.Switch("meds.z", List.of("y", "x", "y"), "x"),
                        new FlagRegistration.Switch("meds.a", List.of("only"), "only")));

        assertThat(registration.routes()).extracting(FlagRegistration.Route::flag).containsExactly("route.a", "route.b");
        assertThat(registration.switches()).extracting(FlagRegistration.Switch::name).containsExactly("meds.a", "meds.z");
        assertThat(registration.switches().getLast().variants()).containsExactly("x", "y");
    }

    @Test
    @DisplayName("quotes, backslashes and control characters in a name are escaped")
    void jsonEscapesText() {
        FlagRegistration registration = new FlagRegistration("meds",
                List.of(new FlagRegistration.Route("route.\"q\"\\\n", true)), List.of());

        assertThat(registration.toJson()).contains("\"flag\":\"route.\\\"q\\\"\\\\\\n\"");
    }
}
