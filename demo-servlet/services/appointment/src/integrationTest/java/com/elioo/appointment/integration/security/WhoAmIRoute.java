package com.elioo.appointment.integration.security;

import java.util.Map;

import org.springframework.boot.test.context.TestComponent;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import com.elioo.appointment.core.security.Caller;

/**
 * A test-only endpoint that answers with the resolved caller, so the kit's security runs without a
 * slice. A {@code @TestComponent}: component scanning skips it, and only a test that imports it
 * has these routes.
 */
@TestComponent
@RestController
public class WhoAmIRoute {

    /** A route for the kit-test role kit-a (never a real service role). */
    public static final String PATH = "/api/v1/test/kit-a/whoami";
    /** A route for the kit-test role kit-b. */
    public static final String DOCTOR_PATH = "/api/v1/test/kit-b/whoami";
    /** A public route: no token needed (accepted: P20). */
    public static final String PUBLIC_PATH = "/api/v1/test/public/ping";

    @GetMapping({PATH, DOCTOR_PATH})
    public Map<String, Object> whoAmI(Caller caller) {
        return Map.of("userId", caller.userId(), "roles", caller.roles());
    }

    @GetMapping(PUBLIC_PATH)
    public String ping() {
        return "pong";
    }
}
