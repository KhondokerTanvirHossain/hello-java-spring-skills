package com.elioo.appointment.core.tenancy;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

/**
 * Tenant and platform routes (P51, R4): every /api route is exactly one of the two, a public route
 * is never a tenant route, and a platform pattern that matches no route is a typo. The context
 * checks bind {@code elioo.tenancy.context} the way the service does.
 */
@DisplayName("TenantRoutes")
class TenantRoutesTest {

    private static final List<String> ROUTES = List.of(
            "/api/v1/meds/patient/readings", "/api/v1/meds/doctor/readings/{id}", "/api/v1/meds/internal/tenants");

    private static TenantRoutes routes(List<String> tenantRoutes, List<String> platformRoutes) {
        return new TenantRoutes(new TenancyProperties(true, "meds", tenantRoutes, platformRoutes, null, null, null, null, null, null, null));
    }

    @Test
    @DisplayName("the default makes every /api route a tenant route and no platform route exists")
    void defaultMakesEveryApiRouteATenantRoute() {
        TenancyProperties defaults = new TenancyProperties(true, "meds", null, null, null, null, null, null, null, null, null);

        assertThat(defaults.tenantRoutes()).containsExactly("/api/**");
        assertThat(defaults.platformRoutes()).isEmpty();
        assertThat(ROUTES).allSatisfy(route -> assertThat(defaults.isTenantRoute(route)).as(route).isTrue());
        assertThat(new TenantRoutes(defaults).offending(ROUTES)).isEmpty();
    }

    @Test
    @DisplayName("a route in both lists is refused, naming the pattern and (both)")
    void routeInBothIsRefused() {
        assertThat(routes(List.of("/api/**"), List.of("/api/v1/meds/internal/**")).offending(ROUTES))
                .containsExactly("/api/v1/meds/internal/tenants (both)");
    }

    @Test
    @DisplayName("a route in neither list is refused, naming the pattern and (neither)")
    void routeInNeitherIsRefused() {
        assertThat(routes(List.of("/api/v1/meds/doctor/**"), List.of()).offending(ROUTES))
                .containsExactly("/api/v1/meds/patient/readings (neither)", "/api/v1/meds/internal/tenants (neither)");
    }

    @Test
    @DisplayName("a public route that is a tenant route is refused; as a platform route it passes")
    void publicRouteMustBePlatform() {
        List<String> withPublic = List.of("/api/v1/meds/patient/readings", "/api/v1/meds/public/register");

        assertThat(routes(List.of("/api/**"), List.of()).offending(withPublic))
                .containsExactly("/api/v1/meds/public/register (public tenant route)");
        assertThat(routes(List.of("/api/v1/meds/patient/**"), List.of("/api/v1/meds/public/**")).offending(withPublic))
                .isEmpty();
    }

    @Test
    @DisplayName("a platform pattern that matches no route is refused, naming the pattern and (matches no route)")
    void platformPatternMatchingNothingIsRefused() {
        assertThat(routes(List.of("/api/v1/meds/patient/**", "/api/v1/meds/doctor/**"),
                List.of("/api/v1/meds/internal/**", "/api/v1/meds/intrnal/**")).offending(ROUTES))
                .containsExactly("/api/v1/meds/intrnal/** (matches no route)");
    }

    @Test
    @DisplayName("routes outside /api are not this check's business")
    void nonApiRoutesAreIgnored() {
        assertThat(routes(List.of("/api/**"), List.of()).offending(List.of("/v3/api-docs", "/api/v1/meds/patient/x")))
                .isEmpty();
    }

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withUserConfiguration(TenancyConfig.class)
            .withPropertyValues("elioo.tenancy.enabled=true", "elioo.tenancy.directory.source=file",
                    "elioo.tenancy.directory.file=classpath:tenancy/no-tenants.json");

    @Test
    @DisplayName("a context of 26 characters is refused: the role name t_<slug>__<context>_rw must fit 63")
    void contextLongerThan25IsRefused() {
        runner.withPropertyValues("elioo.tenancy.context=" + "a".repeat(26))
                .run(context -> assertThat(context).hasFailed());
        runner.withPropertyValues("elioo.tenancy.context=" + "a".repeat(25))
                .run(context -> assertThat(context).hasNotFailed().hasSingleBean(TenantRoutes.class));
    }

    @Test
    @DisplayName("a context with a dash is refused")
    void contextWithDashIsRefused() {
        runner.withPropertyValues("elioo.tenancy.context=my-service")
                .run(context -> assertThat(context).hasFailed());
    }

    @Test
    @DisplayName("tenancy off registers nothing")
    void tenancyOffRegistersNothing() {
        new ApplicationContextRunner().withUserConfiguration(TenancyConfig.class)
                .run(context -> assertThat(context).hasNotFailed().doesNotHaveBean(TenantRoutes.class));
    }
}
