package com.acme.clinic.patient.adapter.in.router;

import static org.springframework.web.reactive.function.server.RouterFunctions.route;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.reactive.function.server.RouterFunction;
import org.springframework.web.reactive.function.server.ServerResponse;

import com.acme.clinic.patient.adapter.in.handler.PatientHandler;

@Configuration
public class PatientRouter {

    public static final String PATIENTS = "/api/v1/clinic/staff/patients";

    @Bean
    public RouterFunction<ServerResponse> patientRoutes(PatientHandler handler) {
        return route()
                .GET(PATIENTS + "/search", handler::search)
                .GET(PATIENTS + "/{id}", handler::getOne)
                .build();
    }
}
