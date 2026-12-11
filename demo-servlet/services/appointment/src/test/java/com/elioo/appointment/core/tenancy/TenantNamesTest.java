package com.elioo.appointment.core.tenancy;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** The names a slug and a context give (contract): they end up in SQL identifiers, so a slug that is not one is refused. */
@DisplayName("TenantNames")
class TenantNamesTest {

    @Test
    @DisplayName("a dash in the slug becomes an underscore in the schema")
    void schemaTurnsDashIntoUnderscore() {
        assertThat(TenantNames.schema("north-clinic")).isEqualTo("t_north_clinic");
        assertThat(TenantNames.schema("alpha")).isEqualTo("t_alpha");
    }

    @Test
    @DisplayName("a role is t_<slug>__<context>_rw or _ro")
    void roleNames() {
        assertThat(TenantNames.role("alpha", "meds", false)).isEqualTo("t_alpha__meds_rw");
        assertThat(TenantNames.role("north-clinic", "meds", true)).isEqualTo("t_north_clinic__meds_ro");
    }

    @Test
    @DisplayName("the longest slug (31) and context (25) give a 63-byte role, Postgres' limit")
    void longestNamesFit63Bytes() {
        String slug = "a" + "b".repeat(30);
        String context = "c".repeat(25);

        String role = TenantNames.role(slug, context, false);

        assertThat(slug).hasSize(31);
        assertThat(role.getBytes(StandardCharsets.UTF_8)).hasSize(63);
    }

    @Test
    @DisplayName("a slug or context outside the contract's form is refused, never put into a name")
    void unsafeNamesAreRefused() {
        assertThatThrownBy(() -> TenantNames.schema("Alpha")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> TenantNames.schema("a; drop schema x")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> TenantNames.schema("a")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> TenantNames.schema("a" + "b".repeat(31))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> TenantNames.role("alpha", "Meds", false)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> TenantNames.role("alpha", "c".repeat(26), false)).isInstanceOf(IllegalArgumentException.class);
    }
}
