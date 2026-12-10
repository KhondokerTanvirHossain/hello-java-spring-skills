package com.elioo.appointment.integration.tenancy;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.TestPropertySource;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.reactive.result.method.annotation.RequestMappingHandlerMapping;

import com.elioo.appointment.core.security.RouteRoleCheck;
import com.elioo.appointment.core.security.RouteTenancy;
import com.elioo.appointment.core.security.SecurityProperties;
import com.elioo.appointment.core.tenancy.TenancyConfig;
import com.elioo.appointment.core.tenancy.TenantRoutes;
import com.elioo.appointment.integration.AbstractIntegrationTest;
import com.elioo.appointment.integration.security.WhoAmIRoute;

/**
 * The startup route check with tenancy on (P51, R4). Its own context (the property below). The
 * routes come from the layer's {@code application-integration.properties}: every route outside the
 * {@code public} role segment is a tenant route, the public ones are platform routes.
 */
@DisplayName("Route tenancy at startup")
@Import(WhoAmIRoute.class)
@TestPropertySource(properties = "elioo.test.context=route-tenancy-check")
class RouteTenancyCheckIntegrationTest extends AbstractIntegrationTest {

    @Autowired
    private RouteRoleCheck routeRoleCheck;

    @Autowired
    private RouteTenancy routeTenancy;

    @Test
    @DisplayName("starts with tenant and platform routes declared: every route is exactly one of them")
    void startsWithTenantAndPlatformRoutesDeclared() {
        assertThat(routeTenancy).isInstanceOf(TenantRoutes.class);
        assertThat(routeRoleCheck.checkedRoutes()).as("routes read (zero would pass for nothing)").isGreaterThanOrEqualTo(3);
    }

    @RestController
    @RequestMapping("/api/v1/meds/doctor/readings")
    static class DoctorRoute {

        @GetMapping
        String list() {
            return "[]";
        }
    }

    @RestController
    @RequestMapping("/api/v1/meds/patient/readings")
    static class PatientRoute {

        @GetMapping
        String list() {
            return "[]";
        }
    }

    static class Routes {

        @Bean
        RequestMappingHandlerMapping mapping() {
            return new RequestMappingHandlerMapping();
        }

        @Bean
        DoctorRoute doctorRoute() {
            return new DoctorRoute();
        }

        @Bean
        PatientRoute patientRoute() {
            return new PatientRoute();
        }

        @Bean
        SecurityProperties securityProperties() {
            return new SecurityProperties(null, null, "roles", List.of("patient", "doctor"), null, null);
        }

        @Bean
        RouteRoleCheck routeRoleCheck(SecurityProperties properties, org.springframework.beans.factory.ObjectProvider<RouteTenancy> tenancy) {
            return new RouteRoleCheck(properties, tenancy);
        }
    }

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withUserConfiguration(TenancyConfig.class, Routes.class)
            .withPropertyValues("elioo.tenancy.enabled=true", "elioo.tenancy.context=meds",
                    "elioo.tenancy.directory.source=file", "elioo.tenancy.directory.file=classpath:tenancy/test-tenants.json");

    @Test
    @DisplayName("refuses start when a route is neither: the cause names the pattern and (neither)")
    void refusesStartWhenARouteIsNeither() {
        runner.withPropertyValues("elioo.tenancy.tenant-routes=/api/v1/meds/doctor/**")
                .run(context -> {
                    assertThat(context).hasFailed();
                    Throwable cause = context.getStartupFailure();
                    while (cause.getCause() != null) {
                        cause = cause.getCause();
                    }
                    assertThat(cause).isInstanceOf(IllegalStateException.class)
                            .hasMessageContaining("Routes that are neither tenant nor platform routes")
                            .hasMessageContaining("/api/v1/meds/patient/readings (neither)");
                });
        runner.withPropertyValues("elioo.tenancy.tenant-routes=/api/v1/meds/doctor/**,/api/v1/meds/patient/**")
                .run(context -> assertThat(context).hasNotFailed());
    }
}
