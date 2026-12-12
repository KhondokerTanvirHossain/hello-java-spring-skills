package com.elioo.appointment.core.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.web.reactive.function.server.RouterFunctions.route;

import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.web.reactive.function.server.RequestPredicates;
import org.springframework.web.reactive.function.server.RouterFunction;
import org.springframework.web.reactive.function.server.ServerResponse;

@DisplayName("RouteRoleCheck")
class RouteRoleCheckTest {

    private static final Set<String> ROLES = Set.of("patient", "doctor");

    @Test
    @DisplayName("a route under a configured role or 'public' passes")
    void configuredRolesPass() {
        assertThat(RouteRoleCheck.offending(List.of(
                "/api/v1/meds/patient/readings", "/api/v2/meds/doctor/readings/{id}", "/api/v1/user/public/register"), ROLES))
                .isEmpty();
    }

    @Test
    @DisplayName("a route under an unconfigured role, a variable role or no role segment is offending")
    void unconfiguredRolesOffend() {
        assertThat(RouteRoleCheck.offending(List.of(
                "/api/v1/meds/nurse/readings", "/api/v1/meds/{role}/readings", "/api/v1/meds", "/api/v1/meds/patient/x"), ROLES))
                .containsExactly("/api/v1/meds/nurse/readings", "/api/v1/meds/{role}/readings", "/api/v1/meds");
    }

    @Test
    @DisplayName("routes outside /api are not this check's business")
    void nonApiRoutesAreIgnored() {
        assertThat(RouteRoleCheck.offending(List.of("/v3/api-docs", "/actuator/health"), ROLES)).isEmpty();
    }

    @Test
    @DisplayName("functional routes are read with their nesting")
    void functionalRoutesAreRead() {
        RouterFunction<ServerResponse> routes = route()
                .GET("/api/v1/meds/patient/readings", request -> ServerResponse.ok().build())
                .nest(org.springframework.web.reactive.function.server.RequestPredicates.path("/api/v1/meds/nurse"),
                        builder -> builder.GET("/readings", request -> ServerResponse.ok().build()))
                .build();
        assertThat(RouteRoleCheck.patternsOf(routes))
                .containsExactly("/api/v1/meds/patient/readings", "/api/v1/meds/nurse/readings");
    }

    @Test
    @DisplayName("every branch of an or-nested or or-routed path is read, at every level")
    void everyOrBranchIsRead() {
        RouterFunction<ServerResponse> routes = route()
                .nest(RequestPredicates.path("/api/v1/meds/patient").or(RequestPredicates.path("/api/v1/meds/nurse")),
                        builder -> builder.GET(RequestPredicates.path("/readings").or(RequestPredicates.path("/notes")),
                                request -> ServerResponse.ok().build()))
                .build();
        List<String> patterns = RouteRoleCheck.patternsOf(routes);
        assertThat(patterns).containsExactlyInAnyOrder("/api/v1/meds/patient/readings", "/api/v1/meds/patient/notes",
                "/api/v1/meds/nurse/readings", "/api/v1/meds/nurse/notes");
        assertThat(RouteRoleCheck.offending(patterns, ROLES))
                .as("the second branch is checked too")
                .containsExactlyInAnyOrder("/api/v1/meds/nurse/readings", "/api/v1/meds/nurse/notes");
    }

    @Test
    @DisplayName("the failure names every offending route and the configured roles")
    void failureNamesTheRoutes() {
        assertThatThrownBy(() -> RouteRoleCheck.verify(List.of("/api/v1/meds/nurse/readings"), ROLES))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("/api/v1/meds/nurse/readings")
                .hasMessageContaining("elioo.security.roles");
    }
}
