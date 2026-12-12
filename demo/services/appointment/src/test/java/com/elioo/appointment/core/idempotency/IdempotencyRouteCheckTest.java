package com.elioo.appointment.core.idempotency;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.core.NestedExceptionUtils;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.reactive.result.method.annotation.RequestMappingHandlerMapping;

/**
 * A public route has no caller, so it has no scope for a key (GUIDE §6, P44): a handler that takes
 * an {@link IdempotencyKey} under {@code public} refuses the start, never a runtime 401.
 */
@DisplayName("IdempotencyRouteCheck")
class IdempotencyRouteCheckTest {

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withBean(RequestMappingHandlerMapping.class)
            .withUserConfiguration(IdempotencyRouteCheck.class);

    /** A public route taking the key. */
    @RestController
    static class PublicRoute {

        @PostMapping("/api/v1/test/public/x")
        String x(IdempotencyKey key) {
            return "x";
        }
    }

    /** A role route taking the key, and a public route that does not take it. */
    @RestController
    static class RoleRoute {

        @PostMapping("/api/v1/test/kit-a/x")
        String x(IdempotencyKey key) {
            return "x";
        }

        @PostMapping("/api/v1/test/public/y")
        String y() {
            return "y";
        }
    }

    @Test
    @DisplayName("a public route taking IdempotencyKey refuses the start, naming the method and the route")
    void publicRouteTakingTheKeyRefusesToStart() {
        runner.withUserConfiguration(PublicRoute.class).run(context -> {
            assertThat(context).hasFailed();
            assertThat(NestedExceptionUtils.getMostSpecificCause(context.getStartupFailure()))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessage("A public route takes IdempotencyKey: POST /api/v1/test/public/x"
                            + " (GUIDE §6: a public route cannot be idempotent)");
        });
    }

    @Test
    @DisplayName("a role route taking IdempotencyKey starts, as does a public route without it")
    void roleRouteTakingTheKeyStarts() {
        runner.withUserConfiguration(RoleRoute.class).run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context.getBean(IdempotencyRouteCheck.class).checkedRoutes()).isEqualTo(1);
        });
    }
}
