package com.elioo.appointment.integration.tenancy;

import static org.springframework.web.reactive.function.server.RouterFunctions.route;

import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.web.reactive.function.server.RouterFunction;
import org.springframework.web.reactive.function.server.ServerResponse;

import com.elioo.appointment.core.security.TenantContext;

import reactor.core.publisher.Mono;

/**
 * A test-only endpoint that answers with the tenant bound in the handler's Reactor context, on a tenant route and on a
 * platform route (P51, R4: the layer's test properties make every {@code public} route a platform route), and logs one
 * line, so the lines the request wrote can be read.
 */
@TestConfiguration
public class TenantProbeRoute {

    /** A tenant route of the kit-test role kit-a. */
    public static final String TENANT_PATH = "/api/v1/test/kit-a/tenant-probe";
    /** A platform route: public, so no token is needed and no tenant is ever bound. */
    public static final String PLATFORM_PATH = "/api/v1/test/public/tenant-probe";
    /** The line the handler logs. */
    public static final String LOG_MESSAGE = "tenant probe";

    private static final Logger log = LoggerFactory.getLogger(TenantProbeRoute.class);

    @Bean
    public RouterFunction<ServerResponse> tenantProbe() {
        return route()
                .GET(TENANT_PATH, request -> probe())
                .GET(PLATFORM_PATH, request -> probe())
                .build();
    }

    private static Mono<ServerResponse> probe() {
        return TenantContext.current().flatMap(tenant -> {
            log.info(LOG_MESSAGE);
            return ServerResponse.ok().bodyValue(Map.of("tenant", tenant.orElse("none")));
        });
    }
}
