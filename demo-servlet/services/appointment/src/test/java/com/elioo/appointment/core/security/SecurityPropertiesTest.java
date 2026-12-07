package com.elioo.appointment.core.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** {@code elioo.security.*} (GUIDE §6, accepted: P20): the role segments a service lists. */
@DisplayName("SecurityProperties")
class SecurityPropertiesTest {

    private static SecurityProperties withRolesClaim(String claim) {
        return new SecurityProperties(SecurityMode.STANDARD, "x-identity", claim, List.of(), "x-roles", null);
    }

    private static SecurityProperties withRoles(List<String> roles) {
        return new SecurityProperties(SecurityMode.STANDARD, "x-identity", "roles", roles, "x-roles", null);
    }

    @Test
    @DisplayName("roles are stripped, blanks dropped and duplicates removed")
    void rolesAreNormalised() {
        assertThat(withRoles(List.of(" patient", "doctor ", "", "patient")).roles())
                .containsExactly("patient", "doctor");
    }

    @Test
    @DisplayName("no roles listed is an empty list, not null")
    void noRolesIsEmpty() {
        assertThat(withRoles(null).roles()).isEmpty();
    }

    @Test
    @DisplayName("'public' is reserved: its routes need no token, so it cannot be a role")
    void publicIsReserved() {
        assertThatThrownBy(() -> withRoles(List.of("public")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("'public'");
    }

    @Test
    @DisplayName("a segment with capitals or other characters is refused")
    void badSegmentIsRefused() {
        assertThatThrownBy(() -> withRoles(List.of("Doctor")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("'Doctor' is not a role segment");
        assertThatThrownBy(() -> withRoles(List.of("night_nurse")))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("a role segment needs the upper-case authority of the same name")
    void authorityIsUpperCase() {
        assertThat(SecurityProperties.authorityOf("night-nurse")).isEqualTo("NIGHT-NURSE");
    }

    @Test
    @DisplayName("the roles claim is a name or a dotted path")
    void rolesClaimAcceptsADottedPath() {
        assertThat(withRolesClaim("realm_access.roles").rolesClaim()).isEqualTo("realm_access.roles");
        assertThat(withRolesClaim("roles").rolesClaim()).isEqualTo("roles");
    }

    @Test
    @DisplayName("a roles claim with an empty segment is refused")
    void rolesClaimWithAnEmptySegmentIsRefused() {
        for (String bad : List.of("realm_access..roles", ".roles", "roles.", "", "a b")) {
            assertThatThrownBy(() -> withRolesClaim(bad))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessage("elioo.security.roles-claim: '" + bad + "' is not a claim path (names separated by dots)");
        }
    }

    @Test
    @DisplayName("the service role is internal-service unless set, and its authority is the upper-case role with Spring's prefix")
    void serviceRoleDefaultsToInternalService() {
        assertThat(withRoles(null).serviceRole()).isEqualTo("internal-service");
        assertThat(withRoles(null).serviceAuthority()).isEqualTo("ROLE_INTERNAL-SERVICE");
        assertThat(new SecurityProperties(null, null, "roles", null, null, "svc").serviceAuthority()).isEqualTo("ROLE_SVC");
    }

    @Test
    @DisplayName("a service role that is not a role segment, or is 'public', is refused")
    void badServiceRoleIsRefused() {
        assertThatThrownBy(() -> new SecurityProperties(null, null, "roles", null, null, "Internal_Service"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("elioo.security.service-role");
        assertThatThrownBy(() -> new SecurityProperties(null, null, "roles", null, null, "public"))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
