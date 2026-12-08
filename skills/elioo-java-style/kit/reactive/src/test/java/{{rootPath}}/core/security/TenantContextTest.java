package {{root}}.core.security;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Optional;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** The tenant of a request, or of a thread that has no request (P51). */
@DisplayName("TenantContext")
class TenantContextTest {

    @Test
    @DisplayName("nothing is bound by default")
    void emptyByDefault() {
        assertThat(TenantContext.current().block()).isEqualTo(Optional.empty());
    }

    @Test
    @DisplayName("closing a scope restores the outer value, however deep")
    void openAndCloseRestoreOuter() {
        try (TenantContext.Scope outer = TenantContext.open("alpha")) {
            assertThat(TenantContext.current().block()).contains("alpha");
            try (TenantContext.Scope inner = TenantContext.open("beta")) {
                assertThat(TenantContext.current().block()).contains("beta");
                try (TenantContext.Scope cleared = TenantContext.open(null)) {
                    assertThat(TenantContext.current().block()).isEmpty();
                }
                assertThat(TenantContext.current().block()).contains("beta");
            }
            assertThat(TenantContext.current().block()).contains("alpha");
        }
        assertThat(TenantContext.current().block()).isEmpty();
    }

    @Test
    @DisplayName("the Reactor context wins over the thread-local")
    void reactorContextWinsOverThreadLocal() {
        try (TenantContext.Scope scope = TenantContext.open("alpha")) {
            Optional<String> read = TenantContext.current().contextWrite(TenantContext.with("beta")).block();

            assertThat(read).contains("beta");
        }
    }

    @Test
    @DisplayName("block() captures the thread-local: a call from a thread with no Reactor context still sees the tenant")
    void blockCapturesThreadLocal() {
        try (TenantContext.Scope scope = TenantContext.open("alpha")) {
            assertThat(TenantContext.current().block()).isEqualTo(Optional.of("alpha"));
        }
    }
}
