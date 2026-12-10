package com.elioo.appointment.core.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.context.event.ContextRefreshedEvent;
import org.springframework.context.support.GenericApplicationContext;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.function.RouterFunction;
import org.springframework.web.servlet.function.RouterFunctions;
import org.springframework.web.servlet.function.ServerResponse;
import org.springframework.web.servlet.function.support.RouterFunctionMapping;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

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

    /** Two routes under one class-level prefix. */
    @RestController
    @RequestMapping("/api/v1/meds")
    static class Readings {

        @GetMapping("/patient/readings")
        String patient() {
            return "[]";
        }

        @GetMapping({"/nurse/readings", "/nurse/readings/latest"})
        String nurse() {
            return "[]";
        }
    }

    @Test
    @DisplayName("annotated routes are read with their class-level prefix, every path of a mapping")
    void annotatedRoutesAreRead() {
        try (GenericApplicationContext context = new GenericApplicationContext()) {
            context.registerBean(Readings.class);
            context.refresh();
            RequestMappingHandlerMapping mapping = new RequestMappingHandlerMapping();
            mapping.setApplicationContext(context);
            mapping.afterPropertiesSet();

            assertThat(RouteRoleCheck.patternsOf(mapping)).containsExactlyInAnyOrder(
                    "/api/v1/meds/patient/readings", "/api/v1/meds/nurse/readings", "/api/v1/meds/nurse/readings/latest");
        }
    }

    @Test
    @DisplayName("the failure names every offending route and the configured roles")
    void failureNamesTheRoutes() {
        assertThatThrownBy(() -> RouteRoleCheck.verify(List.of("/api/v1/meds/nurse/readings"), ROLES))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("/api/v1/meds/nurse/readings")
                .hasMessageContaining("elioo.security.roles");
    }

    private static RouterFunction<ServerResponse> nurseRoute() {
        return RouterFunctions.route()
                .GET("/api/v1/meds/nurse/readings", request -> ServerResponse.ok().body("[]"))
                .build();
    }

    @Test
    @DisplayName("a functional router refuses the start, naming the rule: its routes are the ones this check cannot read")
    void functionalRouterRefusesTheStart() {
        try (GenericApplicationContext context = new GenericApplicationContext()) {
            context.registerBean(RouterFunctionMapping.class, () -> new RouterFunctionMapping(nurseRoute()));
            context.refresh();
            RouteRoleCheck check = new RouteRoleCheck(new SecurityProperties(null, null, "roles", List.of("patient"), null, null),
                    new StaticListableBeanFactory().getBeanProvider(RouteTenancy.class));

            assertThatThrownBy(() -> check.onApplicationEvent(new ContextRefreshedEvent(context)))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("functional router")
                    .hasMessageContaining("GUIDE §6");
        }
    }

    @Test
    @DisplayName("a router mapping with no router function in it (Boot registers one) passes")
    void emptyRouterMappingPasses() {
        assertThat(RouteRoleCheck.routerFunctionsOf(List.of(new RouterFunctionMapping()))).isEmpty();
        assertThat(RouteRoleCheck.routerFunctionsOf(List.of(new RouterFunctionMapping(nurseRoute())))).hasSize(1);
    }
}
