package com.elioo.appointment.integration.security;

import org.springframework.boot.test.context.TestComponent;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * The public route of the kit's own tests ({@link WhoAmIRoute#PUBLIC_PATH}), imported by
 * {@code AbstractIntegrationTest}: every test context has exactly one public route. A service that
 * serves tenants declares its public routes as platform routes (P51, R4); having this one in every
 * context lets the tenancy layer's test properties declare that platform route once.
 */
@TestComponent
@RestController
public class TestPublicRoute {

    @GetMapping(WhoAmIRoute.PUBLIC_PATH)
    public String ping() {
        return "pong";
    }
}
