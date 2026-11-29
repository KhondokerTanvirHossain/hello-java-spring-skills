package com.elioo.appointment.integration.security;

import static org.springframework.web.reactive.function.server.RouterFunctions.route;

import java.util.Map;

import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.web.reactive.function.server.RouterFunction;
import org.springframework.web.reactive.function.server.ServerRequest;
import org.springframework.web.reactive.function.server.ServerResponse;

import com.elioo.appointment.core.security.CallerArgumentResolver;

import reactor.core.publisher.Mono;

/** A test-only endpoint that answers with the resolved caller, so the kit's security runs without a slice. */
@TestConfiguration
public class WhoAmIRoute {

    /** A route for the kit-test role kit-a (never a real service role). */
    public static final String PATH = "/api/v1/test/kit-a/whoami";
    /** A route for the kit-test role kit-b. */
    public static final String DOCTOR_PATH = "/api/v1/test/kit-b/whoami";
    /** A public route: no token needed (accepted: P20). */
    public static final String PUBLIC_PATH = "/api/v1/test/public/ping";

    @Bean
    public RouterFunction<ServerResponse> whoAmI() {
        return route().GET(PATH, WhoAmIRoute::whoAmI)
                .GET(DOCTOR_PATH, WhoAmIRoute::whoAmI)
                .GET(PUBLIC_PATH, request -> ServerResponse.ok().bodyValue("pong"))
                .build();
    }

    private static Mono<ServerResponse> whoAmI(ServerRequest request) {
        return CallerArgumentResolver.from(request)
                .flatMap(caller -> ServerResponse.ok().bodyValue(
                        Map.of("userId", caller.userId(), "roles", caller.roles())));
    }
}
