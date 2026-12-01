package com.elioo.sample.vitalsign.adapter.in.router;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.function.RouterFunction;
import org.springframework.web.servlet.function.RouterFunctions;
import org.springframework.web.servlet.function.ServerResponse;

/**
 * Violation: a functional route on the servlet stack (GUIDE §6). Its role segment is a configured one,
 * so only the "no functional router" rule can refuse it: RouteRoleCheck reads annotated routes only.
 */
@Configuration
public class LegacyReadingRouter {

    @Bean
    public RouterFunction<ServerResponse> legacyReadings() {
        return RouterFunctions.route()
                .GET("/api/v1/meds/patient/legacy-readings", request -> ServerResponse.ok().body("[]"))
                .build();
    }
}
