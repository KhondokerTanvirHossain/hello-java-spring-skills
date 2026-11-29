package com.elioo.appointment.integration.security;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.TestPropertySource;

import com.elioo.appointment.core.security.RouteRoleCheck;
import com.elioo.appointment.core.security.SecurityProperties;
import com.elioo.appointment.integration.AbstractIntegrationTest;

/**
 * The startup route check over the live routes (accepted: P20). Its own context (the property
 * below), so when a route sits under an unconfigured role this test's own failure carries the
 * cause, not another test's cached one.
 */
@DisplayName("Route roles at startup")
@Import(WhoAmIRoute.class)
@TestPropertySource(properties = "elioo.test.context=route-role-check")
class RouteRoleCheckIntegrationTest extends AbstractIntegrationTest {

    @Autowired
    private RouteRoleCheck routeRoleCheck;

    @Test
    @DisplayName("the startup route check read the live routes (a check that read none would pass for nothing)")
    void routeCheckReadTheRoutes() {
        assertThat(routeRoleCheck.checkedRoutes()).isGreaterThanOrEqualTo(3);
    }

    @Autowired
    private SecurityProperties securityProperties;

    @Test
    @DisplayName("the tests keep the service's own roles and add only kit-test roles, so a role missing from application.properties is not masked")
    void testRolesDoNotMaskTheServiceRoles() {
        List<String> serviceRoles = AbstractIntegrationTest.serviceRoles();
        assertThat(serviceRoles).as("roles read from application.properties").isNotEmpty();
        assertThat(AbstractIntegrationTest.KIT_TEST_ROLES).doesNotContainAnyElementsOf(serviceRoles);
        assertThat(securityProperties.roles()).containsAll(serviceRoles).containsAll(AbstractIntegrationTest.KIT_TEST_ROLES);
    }
}
