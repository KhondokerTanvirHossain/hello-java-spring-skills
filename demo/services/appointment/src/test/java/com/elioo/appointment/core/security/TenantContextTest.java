package com.elioo.appointment.core.security;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Optional;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import io.micrometer.context.ContextRegistry;
import reactor.core.publisher.Hooks;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

/** The tenant of a request, or of a thread that has no request (P51). */
@DisplayName("TenantContext")
class TenantContextTest {

    /** What {@code ContextPropagationConfig} and {@code spring.reactor.context-propagation=auto} do in a running service. */
    @BeforeAll
    static void propagateAutomatically() {
        ContextRegistry.getInstance().registerThreadLocalAccessor(TenantContext.accessor());
        Hooks.enableAutomaticContextPropagation();
    }

    @AfterAll
    static void stopPropagating() {
        Hooks.disableAutomaticContextPropagation();
    }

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

    @Test
    @DisplayName("the registered accessor carries the thread-local across a thread hop, and puts nothing behind")
    void accessorCarriesTheTenantAcrossAThreadHop() {
        try (TenantContext.Scope scope = TenantContext.open("alpha")) {
            // inside the hop the chain runs on another thread, whose own thread-local only the accessor can fill
            String seen = Mono.just("hop")
                    .publishOn(Schedulers.boundedElastic())
                    .map(hop -> Thread.currentThread().getName() + "|" + TenantContext.current().block().orElse("none"))
                    .block();
            Optional<String> afterHop = Mono.just("hop")
                    .publishOn(Schedulers.boundedElastic())
                    .then(TenantContext.current())
                    .block();

            assertThat(seen).startsWith("boundedElastic").endsWith("|alpha");
            assertThat(afterHop).contains("alpha");
        }
        String leaked = Mono.just("hop")
                .publishOn(Schedulers.boundedElastic())
                .map(hop -> TenantContext.current().block().orElse("none"))
                .block();
        assertThat(leaked).as("the hop's thread keeps no tenant once the scope is closed").isEqualTo("none");
    }
}
