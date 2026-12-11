package com.elioo.appointment.integration.tenancy;

import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.test.context.TestComponent;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import com.elioo.appointment.core.security.TenantContext;

/**
 * A test-only endpoint that answers with the tenant bound on the handler's thread, on a tenant route and on a platform
 * route (P51, R4: the layer's test properties make every {@code public} route a platform route), and logs one line, so
 * the lines the request wrote can be read.
 */
@TestComponent
@RestController
public class TenantProbeRoute {

    /** A tenant route of the kit-test role kit-a. */
    public static final String TENANT_PATH = "/api/v1/test/kit-a/tenant-probe";
    /** A platform route: public, so no token is needed and no tenant is ever bound. */
    public static final String PLATFORM_PATH = "/api/v1/test/public/tenant-probe";
    /** The line the handler logs. */
    public static final String LOG_MESSAGE = "tenant probe";

    private static final Logger log = LoggerFactory.getLogger(TenantProbeRoute.class);

    @GetMapping({TENANT_PATH, PLATFORM_PATH})
    public Map<String, Object> probe() {
        log.info(LOG_MESSAGE);
        return Map.of("tenant", TenantContext.current().orElse("none"));
    }
}
