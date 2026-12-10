package com.elioo.appointment.integration.security;

import static org.springframework.web.reactive.function.server.RouterFunctions.route;

import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.web.reactive.function.server.RouterFunction;
import org.springframework.web.reactive.function.server.ServerResponse;

/**
 * The public route of the kit's own tests ({@link WhoAmIRoute#PUBLIC_PATH}), imported by
 * {@code AbstractIntegrationTest}: every test context has exactly one public route. A service that
 * serves tenants declares its public routes as platform routes (P51, R4); having this one in every
 * context lets the tenancy layer's test properties declare that platform route once.
 */
@TestConfiguration
public class TestPublicRoute {

    @Bean
    public RouterFunction<ServerResponse> testPublicPing() {
        return route().GET(WhoAmIRoute.PUBLIC_PATH, request -> ServerResponse.ok().bodyValue("pong")).build();
    }
}
