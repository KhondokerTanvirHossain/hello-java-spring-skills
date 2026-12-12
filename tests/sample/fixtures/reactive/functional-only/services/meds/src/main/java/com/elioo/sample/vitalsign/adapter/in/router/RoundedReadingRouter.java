package com.elioo.sample.vitalsign.adapter.in.router;

import static org.springframework.web.reactive.function.server.RouterFunctions.route;

import org.springdoc.core.annotations.RouterOperation;
import org.springdoc.core.annotations.RouterOperations;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.reactive.function.server.RouterFunction;
import org.springframework.web.reactive.function.server.ServerResponse;

import com.elioo.sample.core.constant.RouteNames;
import com.elioo.sample.core.flags.Unreleased;
import com.elioo.sample.vitalsign.adapter.in.handler.RoundedReadingHandler;

/**
 * Sample fixture, functional mode (GUIDE §15): the unreleased route. The route attribute
 * {@code Unreleased.class.getName()} = {@code true}, set right after the route, marks it; until its
 * flag {@code route.POST./api/v1/meds/patient/rounded-readings} exists and is on, it answers exactly
 * like a route that does not exist (404 {@code HTTP_404}).
 */
@Configuration
public class RoundedReadingRouter {

    @Bean
    @RouterOperations({
        @RouterOperation(path = RouteNames.ROUNDED_READING, method = RequestMethod.POST,
            beanClass = RoundedReadingHandler.class, beanMethod = "round")
    })
    public RouterFunction<ServerResponse> roundedReadingRoutes(RoundedReadingHandler handler) {
        return route()
                .POST(RouteNames.ROUNDED_READING, handler::round)
                .withAttribute(Unreleased.class.getName(), true)
                .build();
    }
}
