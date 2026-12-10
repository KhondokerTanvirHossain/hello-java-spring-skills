package com.elioo.appointment.integration.security;

import java.util.LinkedHashMap;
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
    /** A public route: no token needed (accepted: P20). Served by {@link TestPublicRoute}, which every integration test has. */
    public static final String PUBLIC_PATH = "/api/v1/test/public/ping";
    /** The caller on a public route (a platform route under tenancy, P51): a token is read when sent, none is needed. */
    public static final String PUBLIC_WHOAMI_PATH = "/api/v1/test/public/whoami";

    @GetMapping({PATH, DOCTOR_PATH, PUBLIC_WHOAMI_PATH})
    public Map<String, Object> whoAmI(Caller caller) {
        Map<String, Object> answer = new LinkedHashMap<>();
        answer.put("userId", caller.userId());
        answer.put("roles", caller.roles());
        if (caller.hasTenant()) {
            answer.put("tenantId", caller.tenantId());
        }
        return answer;
    }
}
