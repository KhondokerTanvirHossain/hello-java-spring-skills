package com.elioo.appointment.core.tenancy;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("Tenant SQL")
class TenantSqlTest {

    @Test
    @DisplayName("the first statements are the contract's three, with the _rw role")
    void readWrite() {
        assertThat(TenantSql.firstStatements("alpha", "meds", false)).isEqualTo(
                "SET LOCAL search_path TO t_alpha, ref; SET LOCAL ROLE t_alpha__meds_rw; SET LOCAL app.tenant = 'alpha'");
    }

    @Test
    @DisplayName("a read-only transaction takes the _ro role")
    void readOnly() {
        assertThat(TenantSql.firstStatements("alpha", "meds", true)).contains("SET LOCAL ROLE t_alpha__meds_ro;");
    }

    @Test
    @DisplayName("a dash is an underscore in the schema and the role, and stays in app.tenant")
    void dashedSlug() {
        assertThat(TenantSql.firstStatements("north-clinic", "meds", false)).isEqualTo(
                "SET LOCAL search_path TO t_north_clinic, ref; SET LOCAL ROLE t_north_clinic__meds_rw; "
                        + "SET LOCAL app.tenant = 'north-clinic'");
    }

    @Test
    @DisplayName("a slug or context outside the contract's forms is refused, never put into SQL")
    void refusesUnsafeNames() {
        assertThatThrownBy(() -> TenantSql.firstStatements("a'; DROP TABLE x; --", "meds", false))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> TenantSql.firstStatements("alpha", "meds; --", false))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
