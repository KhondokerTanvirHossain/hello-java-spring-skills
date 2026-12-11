package com.elioo.appointment.integration.security;

import static org.springframework.web.reactive.function.server.RouterFunctions.route;

import java.util.LinkedHashMap;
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
    /** A public route: no token needed (accepted: P20). Served by {@link TestPublicRoute}, which every integration test has. */
    public static final String PUBLIC_PATH = "/api/v1/test/public/ping";
    /** The caller on a public route (a platform route under tenancy, P51): a token is read when sent, none is needed. */
    public static final String PUBLIC_WHOAMI_PATH = "/api/v1/test/public/whoami";

    @Bean
    public RouterFunction<ServerResponse> whoAmI() {
        return route().GET(PATH, WhoAmIRoute::whoAmI)
                .GET(DOCTOR_PATH, WhoAmIRoute::whoAmI)
                .GET(PUBLIC_WHOAMI_PATH, WhoAmIRoute::whoAmI)
                .build();
    }

    private static Mono<ServerResponse> whoAmI(ServerRequest request) {
        return CallerArgumentResolver.from(request)
                .flatMap(caller -> {
                    Map<String, Object> answer = new LinkedHashMap<>();
                    answer.put("userId", caller.userId());
                    answer.put("roles", caller.roles());
                    if (caller.hasTenant()) {
                        answer.put("tenantId", caller.tenantId());
                    }
                    return ServerResponse.ok().bodyValue(answer);
                });
    }
}
