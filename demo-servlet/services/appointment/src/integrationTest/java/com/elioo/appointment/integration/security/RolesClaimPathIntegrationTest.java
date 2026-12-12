package com.elioo.appointment.integration.security;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.TestPropertySource;

import com.elioo.appointment.integration.AbstractIntegrationTest;

/** Roles read from a dotted claim path (GUIDE §6, decided: D4): the provider nests them, the service says where. */
@DisplayName("Security, roles from a claim path")
@Import(WhoAmIRoute.class)
@TestPropertySource(properties = "elioo.security.roles-claim=realm_access.roles")
class RolesClaimPathIntegrationTest extends AbstractIntegrationTest {

    @Test
    @DisplayName("nested lower-case roles reach the role route, upper-cased")
    void nestedLowerCaseRolesReachTheRoleRoute() {
        restTestClient.get().uri(WhoAmIRoute.PATH)
                .headers(headers -> headers.setBearerAuth(TestJwts.withClaim("user-a", "realm_access",
                        Map.of("roles", List.of("kit-a", "offline_access")))))
                .exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.roles[?(@ == 'KIT-A')]").exists();
    }

    @Test
    @DisplayName("a token without the path is 403 on a role route and a public route needs no token")
    void missingPathIs403OnARoleRouteAnd200OnAPublicOne() {
        restTestClient.get().uri(WhoAmIRoute.PATH)
                .headers(headers -> headers.setBearerAuth(TestJwts.token("user-a", "KIT-A")))
                .exchange()
                .expectStatus().isForbidden();
        restTestClient.get().uri(WhoAmIRoute.PUBLIC_PATH)
                .exchange()
                .expectStatus().isOk();
    }

    @Test
    @DisplayName("a middle segment that is not an object gives no roles: 403, not 500")
    void middleSegmentNotAnObjectGivesNoRoles() {
        restTestClient.get().uri(WhoAmIRoute.PATH)
                .headers(headers -> headers.setBearerAuth(TestJwts.withClaim("user-a", "realm_access", "kit-a")))
                .exchange()
                .expectStatus().isForbidden();
    }
}
