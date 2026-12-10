package com.elioo.appointment.core.security;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Optional;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** The tenant bound on this thread (P51). */
@DisplayName("TenantContext")
class TenantContextTest {

    @Test
    @DisplayName("nothing is bound by default")
    void emptyByDefault() {
        assertThat(TenantContext.current()).isEmpty();
    }

    @Test
    @DisplayName("closing a scope restores the outer value, however deep")
    void openAndCloseRestoreOuter() {
        try (TenantContext.Scope outer = TenantContext.open("alpha")) {
            assertThat(TenantContext.current()).contains("alpha");
            try (TenantContext.Scope inner = TenantContext.open("beta")) {
                assertThat(TenantContext.current()).contains("beta");
                try (TenantContext.Scope cleared = TenantContext.open(null)) {
                    assertThat(TenantContext.current()).isEmpty();
                }
                assertThat(TenantContext.current()).contains("beta");
            }
            assertThat(TenantContext.current()).contains("alpha");
        }
        assertThat(TenantContext.current()).isEqualTo(Optional.empty());
    }
}
