package com.elioo.appointment.core.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Set;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** The caller and its optional tenant (P51). */
@DisplayName("Caller")
class CallerTest {

    @Test
    @DisplayName("a tenant is optional, and a caller with one says so")
    void tenantIsOptional() {
        Caller none = new Caller("user-a", Set.of("DOCTOR"), null);
        Caller alpha = new Caller("user-a", Set.of("DOCTOR"), "alpha");

        assertThat(none.hasTenant()).isFalse();
        assertThat(none.tenantId()).isNull();
        assertThat(alpha.hasTenant()).isTrue();
        assertThat(alpha.tenantId()).isEqualTo("alpha");
        assertThat(new Caller("user-a", Set.of(), "north-clinic").tenantId()).isEqualTo("north-clinic");
    }

    @Test
    @DisplayName("a tenant id must be a slug")
    void tenantMustBeASlug() {
        String tooLong = "a" + "b".repeat(31);
        for (String notASlug : new String[] {"Alpha", "a", tooLong, "1alpha", "al_pha", "../x", "", " alpha"}) {
            assertThatThrownBy(() -> new Caller("user-a", Set.of(), notASlug))
                    .as("tenant id '%s'", notASlug)
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessage("A tenant id is a slug");
        }
        assertThat(new Caller("user-a", Set.of(), "a" + "b".repeat(30)).tenantId()).hasSize(31);
    }

    @Test
    @DisplayName("the two-argument caller, which every caller that predates tenancy uses, has no tenant")
    void twoArgumentCallerHasNoTenant() {
        Caller caller = new Caller("user-a", Set.of("DOCTOR"));

        assertThat(caller.tenantId()).isNull();
        assertThat(caller.hasTenant()).isFalse();
        assertThat(caller.hasRole("DOCTOR")).isTrue();
    }
}
