package com.elioo.appointment.core.security;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** Roles from a claim name or a dotted path, normalised (GUIDE §6, decided: D4). */
@DisplayName("RolesClaim")
class RolesClaimTest {

    @Test
    @DisplayName("a top-level claim name")
    void topLevelName() {
        assertThat(RolesClaim.read(Map.of("roles", List.of("DOCTOR")), "roles")).containsExactly("DOCTOR");
    }

    @Test
    @DisplayName("a dotted path, roles upper-cased")
    void dottedPath() {
        Map<String, Object> claims = Map.of("realm_access", Map.of("roles", List.of("doctor", "offline_access")));
        assertThat(RolesClaim.read(claims, "realm_access.roles")).containsExactlyInAnyOrder("DOCTOR", "OFFLINE_ACCESS");
    }

    @Test
    @DisplayName("a missing path is no roles")
    void missingIsEmpty() {
        assertThat(RolesClaim.read(Map.of("sub", "user-a"), "realm_access.roles")).isEmpty();
        assertThat(RolesClaim.read(Map.of(), "roles")).isEmpty();
    }

    @Test
    @DisplayName("a value that is not a list is no roles")
    void nonListIsEmpty() {
        assertThat(RolesClaim.read(Map.of("roles", "DOCTOR"), "roles")).isEmpty();
    }

    @Test
    @DisplayName("a middle segment that is not an object is no roles")
    void middleNotAnObjectIsEmpty() {
        assertThat(RolesClaim.read(Map.of("realm_access", "doctor"), "realm_access.roles")).isEmpty();
    }

    @Test
    @DisplayName("items that are not strings are skipped")
    void nonStringItemsSkipped() {
        assertThat(RolesClaim.read(Map.of("roles", Arrays.asList("doctor", 7, null, List.of("x"))), "roles"))
                .containsExactly("DOCTOR");
    }

    @Test
    @DisplayName("roles are stripped and upper-cased, blanks skipped")
    void whitespaceAndCaseNormalised() {
        assertThat(RolesClaim.read(Map.of("roles", List.of(" Doctor ", "", "  ")), "roles")).containsExactly("DOCTOR");
    }

    @Test
    @DisplayName("upper-casing ignores the default locale (Turkish: title is TITLE, not TİTLE)")
    void upperCaseIgnoresTheDefaultLocale() {
        Locale previous = Locale.getDefault();
        Locale.setDefault(Locale.forLanguageTag("tr"));
        try {
            assertThat(RolesClaim.read(Map.of("roles", List.of("title")), "roles")).containsExactly("TITLE");
            assertThat(RolesClaim.normalise("title")).isEqualTo("TITLE");
        } finally {
            Locale.setDefault(previous);
        }
    }
}
